package io.embrace.android.embracesdk.internal.arch.datasource

import androidx.annotation.CallSuper
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.SessionPartChangeListener
import io.embrace.android.embracesdk.internal.arch.SessionPartEndListener
import io.embrace.android.embracesdk.internal.arch.limits.UpToLimitStrategy
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.SystemStateValue
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.state.HostedStateReportHandler
import io.embrace.android.embracesdk.internal.state.StateChannels
import io.embrace.android.embracesdk.internal.state.StateCounts
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Base [DataSource] to handle State updates in a unified way. This will create the right objects to represent a state in the data model,
 * as well as track and put in the common metadata expected by the backend.
 *
 * When state capture begins, a span will be cut for each session part that it overlaps with. By default, state capture begins when the
 * data source is created, but it can be deferred to when [onStateChange] is first called if [captureStateOnCreation] is overridden and
 * set to false.
 *
 * When [recorded] is true no span token is created. [onDataCaptureEnabled] emits a [StateDeclaration] and an initial
 * [StateUpdate] with [defaultValue] on the event bus, and [onStateChange] emits a [StateUpdate] for each new value.
 */
abstract class StateDataSource<T : Any>(
    private val args: InstrumentationArgs,
    private val stateTypeFactory: (initialValue: T) -> SchemaType.State<T>,
    defaultValue: T,
    maxTransitions: Int = DEFAULT_MAX_TRANSITIONS,
    changeAttributeKeys: List<String> = emptyList(),
) : SessionPartEndListener, SessionPartChangeListener, DataSourceImpl(
    args = args,
    limitStrategy = UpToLimitStrategy { maxTransitions },
    instrumentationName = "${stateTypeFactory(defaultValue).stateName}_state_data_source",
) {
    val stateAttributeKey: String = "emb.state.${stateTypeFactory(defaultValue).stateName}"

    /**
     * Attribute key under which the type of the current state value is stored when the state value is a system value.
     */
    val stateValueTypeAttributeKey: String = "$stateAttributeKey.value_type"

    /**
     * If true, state capture will begin when [onDataCaptureEnabled] is called. Otherwise, it will happen lazily when [onStateChange]
     * is first invoked using the new value as the initial state.
     */
    protected open val captureStateOnCreation: Boolean = true

    private val currentState: AtomicReference<T> = AtomicReference(defaultValue)

    /**
     * Whether state goes to the SDK's ordered recorder rather than into a span of this data source's own.
     */
    protected val recorded: Boolean = args.configService.stateRecorderEnabled

    /**
     * Serialises [publish] when [recorded]. Comparing against the published value and emitting the update have to be one
     * step, or concurrent callers could emit in a different order than they compared in.
     */
    private val reportLock = Any()

    /**
     * Whether the state has been declared to the recorder, guarded by [reportLock].
     */
    private var declared = false

    /**
     * The value last published to the recorder, guarded by [reportLock]. Null until the state is declared, and from then on
     * for as long as no report has given it a value.
     */
    private var publishedValue: StateValue? = null

    /**
     * Dropped changes that were reported while the state had no value to pass them on with, guarded by [reportLock]. They go
     * out with the state's first value.
     */
    private var heldBackDrops = 0

    private val declaration: StateDeclaration by lazy {
        StateDeclaration(
            name = stateTypeFactory(defaultValue).stateName,
            changeLimit = maxTransitions,
            attributeKeys = changeAttributeKeys,
            hostedReports = if (acceptsHostedReports) HostedStateReportHandler(::onHostedReport) else null,
        )
    }

    /**
     * Whether a layer hosted on top of the SDK may report values of this state.
     */
    protected open val acceptsHostedReports: Boolean = false

    /**
     * The value a hosted layer's [text] stands for, or null if this state cannot take it. Never called with an empty string.
     */
    protected open fun hostedValue(text: String): T? = null
    private val partStateToken: AtomicReference<SessionPartStateToken<T>?> = AtomicReference()
    private val unrecordedTransitions = AtomicReference(noUnrecordedTransitions)
    private val stateCaptureActive = AtomicBoolean(false)

    /**
     * Held while state capture begins and while a part change takes or starts the part's state span. The first capture can
     * run on any thread, as an async source's does, so this orders it against a part change: either it begins capture first
     * and the part change then ends its span and starts the next part's, or the part change goes first and the first capture
     * starts the one span for the new part.
     */
    private val partStateLock = Any()

    /**
     * Whether a part change has ended the part's state span and not yet started the next part's, guarded by [partStateLock].
     * The ending part is still the active one meanwhile, so a first capture then leaves the next part's span to the part change
     * rather than start one for the part that is ending.
     */
    private var partEnding = false

    /**
     * Notify that the state has changed at the given time to the given value, with the given number of transitions dropped by the
     * instrumentation since the last time this data source was notified of a state change.
     */
    fun onStateChange(
        newState: T,
        transitionTimeMs: Long,
        transitionAttributes: Map<String, String> = emptyMap(),
        droppedTransitions: Int = 0,
    ) {
        if (recorded) {
            publish(newState, transitionTimeMs, transitionAttributes, droppedTransitions)
            return
        }
        if (!stateCaptureActive.get()) {
            startStateCapture()
        }

        val oldState = currentState.getAndSet(newState)
        val outgoingAttributes = if (newState != oldState) outgoingValueAttributes(oldState) else emptyMap()
        val currentStateToken = partStateToken.get()
        // Track the number of transitions dropped by instrumentation that didn't cause this to be invoked
        unrecordedTransitions.updateDroppedByInstrumentation(droppedTransitions)
        if (currentStateToken != null) {
            var droppedByLimit = newState != oldState
            captureTelemetry(
                inputValidation = { newState != oldState },
                invalidInputCallback = {
                    // Input validation failing means the transition didn't change the state value, so keep track of it as unrecorded
                    unrecordedTransitions.updateDroppedByInstrumentation(1)
                },
            ) {
                droppedByLimit = false
                val droppedTransitions = unrecordedTransitions.getAndSet(noUnrecordedTransitions)
                val transitionRecorded = currentStateToken.update(
                    newValue = newState,
                    transitionTimeMs = transitionTimeMs,
                    transitionAttributes = if (outgoingAttributes.isEmpty()) {
                        transitionAttributes
                    } else {
                        outgoingAttributes + transitionAttributes
                    },
                    unrecordedTransitions = droppedTransitions,
                )
                // If the transition was not recorded by the token, it means the associated session has ended.
                // Add that transition as occurring outside of a session and also add back unrecorded transitions we tried to record.
                if (!transitionRecorded) {
                    unrecordedTransitions.incrementCount(
                        notInSession = droppedTransitions.notInSession + 1,
                        droppedByInstrumentation = droppedTransitions.droppedByInstrumentation,
                    )
                }
            }
            // A valid transition that never reached the action was refused by the limit strategy
            if (droppedByLimit) {
                unrecordedTransitions.updateDroppedByInstrumentation(1)
            }
        } else {
            // The token not existing means a session hasn't been created yet
            unrecordedTransitions.updateNotInSession(1)
        }
    }

    /**
     * Return the current state value
     */
    fun getCurrentStateValue(): T = currentState.get()

    /**
     * Return the attributes that represent the current state value, i.e. the literal value and type, if applicable.
     */
    fun currentStateAttributes(): Map<String, Any> {
        if (recorded) {
            return emptyMap()
        }
        val value = currentState.get()
        return buildMap {
            put(stateAttributeKey, value)
            SchemaType.State.valueType(value)?.let { valueType ->
                put(stateValueTypeAttributeKey, valueType)
            }
        }
    }

    /**
     * Returns true if the data source is currently active
     */
    fun isActive(): Boolean = stateCaptureActive.get()

    /**
     * Attributes describing the state [value] being left, added to the transition away from it.
     */
    protected open fun outgoingValueAttributes(value: T): Map<String, String> = emptyMap()

    @CallSuper
    override fun onDataCaptureEnabled() {
        if (recorded) {
            declare()
        } else if (captureStateOnCreation) {
            startStateCapture()
        }
    }

    @CallSuper
    override fun onPreSessionEnd() {
        if (recorded) {
            return
        }
        synchronized(partStateLock) {
            partEnding = true
            partStateToken.getAndSet(null)
        }?.apply {
            end(unrecordedTransitions.getAndSet(noUnrecordedTransitions))
        }
    }

    @CallSuper
    override fun onPostSessionChange() {
        if (recorded) {
            return
        }
        synchronized(partStateLock) {
            partEnding = false
            createSessionStateSpan(currentState.get())
        }
    }

    /**
     * Emits the declaration and then an update with the default value. Only the first call does anything. If the default
     * value's string is empty no update follows the declaration, and the state has no value until a report supplies one.
     */
    private fun declare() {
        val firstValueRefused = synchronized(reportLock) {
            if (declared) {
                return
            }
            declared = true
            stateCaptureActive.set(true)
            args.eventBus.emit(StateChannels.DECLARATION, declaration)
            val first = currentState.get().toStateValue()
            if (first.text.isEmpty()) {
                true
            } else {
                publishedValue = first
                args.eventBus.emit(StateChannels.UPDATE, StateUpdate(declaration, first, clock.now()))
                false
            }
        }
        if (firstValueRefused) {
            count(StateCounts.HOSTED_VALUE)
        }
    }

    /**
     * Judges one report and publishes it if it is a change, or if it carries a count of changes the instrumentation dropped.
     * A report that is refused is counted here, after [reportLock] has been released.
     */
    private fun publish(newState: T, timeMs: Long, extraAttributes: Map<String, String>, dropped: Int) {
        val refusal = synchronized(reportLock) {
            judge(newState, timeMs, extraAttributes, dropped)
        }
        if (refusal != null) {
            count(refusal)
        }
    }

    /**
     * Does the work of [publish] with [reportLock] held, and returns the name to count a refused report under, or null.
     */
    private fun judge(newState: T, timeMs: Long, extraAttributes: Map<String, String>, dropped: Int): String? {
        if (!declared) {
            return StateCounts.UNDECLARED_UPDATE
        }
        val held = publishedValue
        val value = newState.toStateValue()
        val refusal = when {
            value.text.isEmpty() -> StateCounts.HOSTED_VALUE
            timeMs < args.processStartTimeMs || timeMs > clock.now() -> StateCounts.TIME_REFUSED
            else -> null
        }
        if (refusal != null) {
            // neither an empty value nor a bad timestamp says anything about the dropped count, so that part is still passed on
            passOnDrops(held, dropped)
            return refusal
        }

        val changed = value != held
        val drops = withHeldBackDrops(dropped)
        if (!changed && drops <= 0) {
            return null
        }
        var attributes = emptyMap<String, String>()
        if (changed) {
            // always called on a change: the call has the side effect of clearing the tallies for the new value
            val outgoing = outgoingValueAttributes(currentState.get())
            if (drops <= 0 && held != null) {
                attributes = if (extraAttributes.isEmpty()) outgoing else outgoing + extraAttributes
            }
            currentState.set(newState)
            publishedValue = value
        }
        args.eventBus.emit(StateChannels.UPDATE, StateUpdate(declaration, value, timeMs, attributes, drops))
        return null
    }

    /**
     * Passes on the [dropped] count of a report that was itself refused: with a repeat of the value the state holds, or, while
     * it holds none, with its first value when that comes.
     */
    private fun passOnDrops(held: StateValue?, dropped: Int) {
        if (dropped <= 0) {
            return
        }
        if (held != null) {
            args.eventBus.emit(StateChannels.UPDATE, StateUpdate(declaration, held, clock.now(), droppedCount = dropped))
        } else {
            heldBackDrops = (heldBackDrops.toLong() + dropped).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }

    /**
     * Returns [dropped] with any count held back for the state's first value added to it, and holds nothing back any more.
     * With nothing held back [dropped] is returned as it is.
     */
    private fun withHeldBackDrops(dropped: Int): Int {
        val held = heldBackDrops
        if (held == 0) {
            return dropped
        }
        heldBackDrops = 0
        return if (dropped > 0) (held.toLong() + dropped).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else held
    }

    private fun onHostedReport(text: String, timestampMs: Long) {
        // hostedValue is not called for an empty string
        val value = if (text.isEmpty()) null else hostedValue(text)
        if (value == null) {
            count(StateCounts.HOSTED_VALUE)
        } else {
            publish(value, timestampMs, emptyMap(), 0)
        }
    }

    private fun T.toStateValue(): StateValue = StateValue.of(toString(), this is SystemStateValue)

    private fun count(name: String) = telemetryService.trackAppliedLimit(name, AppliedLimitType.DROP)

    private fun startStateCapture() {
        synchronized(partStateLock) {
            if (stateCaptureActive.compareAndSet(false, true) && !partEnding) {
                createSessionStateSpan(currentState.get())
            }
        }
    }

    private fun createSessionStateSpan(initialValue: T) {
        if (stateCaptureActive.get() && args.sessionPartId() != null) {
            errorHandler.guardSdkCode(SdkErrorType.SessionStateCreationFail) {
                val token = args.destination.startSessionPartStateCapture(
                    state = stateTypeFactory(initialValue),
                )
                // a part change normally finds the previous part's span already taken, but one still open must not be left in
                // progress for the rest of the process
                partStateToken.getAndSet(token)?.end()
            }
        }
    }

    private fun AtomicReference<UnrecordedTransitions>.updateNotInSession(count: Int) {
        incrementCount(notInSession = count)
    }

    private fun AtomicReference<UnrecordedTransitions>.updateDroppedByInstrumentation(count: Int) {
        incrementCount(droppedByInstrumentation = count)
    }

    private fun AtomicReference<UnrecordedTransitions>.incrementCount(notInSession: Int = 0, droppedByInstrumentation: Int = 0) {
        while (true) { // CAS loop
            val oldValue = get()
            val replacement = UnrecordedTransitions(
                notInSession = oldValue.notInSession + notInSession,
                droppedByInstrumentation = oldValue.droppedByInstrumentation + droppedByInstrumentation,
            )

            if (compareAndSet(oldValue, replacement)) {
                return
            }
        }
    }
}

/**
 * Maximum transitions per state span that the backend can expect. This could be overridable in the future, at which point the max value
 * should be encoded in the data.
 */
private const val DEFAULT_MAX_TRANSITIONS = 100
