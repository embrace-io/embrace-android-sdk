package io.embrace.android.embracesdk.internal.arch.datasource

import androidx.annotation.CallSuper
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.SessionPartChangeListener
import io.embrace.android.embracesdk.internal.arch.SessionPartEndListener
import io.embrace.android.embracesdk.internal.arch.limits.UpToLimitStrategy
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.SystemStateValue
import io.embrace.android.embracesdk.internal.config.resolved.isAppStateEnabled
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.cutStateValue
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
 * When the SDK journals state, the data source creates no span. At capture start it emits one declaration, using
 * [maxTransitions] as the per-session-part change limit and [changeAttributeKeys] as the allowed extra keys on a
 * change, sets the initial value right away, and afterwards emits a [StateUpdate] whenever a report alters the current
 * value. Session part boundaries need no handling here, and no limit is enforced by the data source itself.
 */
abstract class StateDataSource<T : Any>(
    private val args: InstrumentationArgs,
    private val stateTypeFactory: (initialValue: T) -> SchemaType.State<T>,
    private val defaultValue: T,
    private val maxTransitions: Int = DEFAULT_MAX_TRANSITIONS,
    private val changeAttributeKeys: List<String> = emptyList(),
) : SessionPartEndListener, SessionPartChangeListener, DataSourceImpl(
    args = args,
    limitStrategy = UpToLimitStrategy { maxTransitions },
    instrumentationName = "${stateTypeFactory(defaultValue).stateName}_state_data_source",
) {
    /**
     * The name of the state this data source defines.
     */
    val stateName: String = stateTypeFactory(defaultValue).stateName

    val stateAttributeKey: String = "emb.state.$stateName"

    /**
     * Whether the SDK journals state. Read once so a data source behaves consistently until the process exits.
     */
    protected val journaled: Boolean = args.configService.config.isAppStateEnabled()

    /**
     * Held for an entire report when the SDK journals state: comparing against the current value, collecting the
     * attributes of the outgoing value, and delivering the update. Without it, two threads could interleave these steps
     * and the older value would be the final one emitted.
     */
    private val reportLock = Any()

    /**
     * What this data source says of its state. Every update it makes carries it.
     */
    private val declaration = StateDeclaration(stateName, maxTransitions, changeAttributeKeys)

    /**
     * The value the last update emitted gave the state, guarded by [reportLock]. Null until the state's first value.
     */
    private var held: StateValue? = null

    /**
     * Whether the state has been declared, guarded by [reportLock].
     */
    private var declared = false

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
        if (journaled) {
            report(
                text = newState.toString(),
                generated = newState is SystemStateValue,
                timeMs = transitionTimeMs,
                reporterAttributes = transitionAttributes,
                droppedChanges = droppedTransitions,
                typedValue = newState,
            )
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
     * Accepts a value for this state reported by a layer hosted on the SDK, which can see things the SDK cannot, such as
     * the screen a hosted framework is showing. It is processed exactly like the data source's own reports, so the most
     * recent report wins no matter where it came from. A hosted value is never flagged as SDK-generated.
     *
     * It does nothing unless the SDK journals state.
     */
    fun onHostedReport(value: String, timeMs: Long) {
        if (journaled) {
            report(
                text = value,
                generated = false,
                timeMs = timeMs,
                reporterAttributes = emptyMap(),
                droppedChanges = 0,
                typedValue = null,
            )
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
        if (journaled) {
            // the state reaches every log from the one snapshot the recorder holds, and never from here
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
     * Attributes known for [value], the value being replaced, when the SDK journals state. It is only invoked for a real
     * change, because collecting them can reset accumulated data.
     */
    protected open fun attributesOfValueBeingLeft(value: StateValue): Map<String, String> = emptyMap()

    /**
     * Attributes describing the state [value] being left, added to the transition away from it.
     */
    protected open fun outgoingValueAttributes(value: T): Map<String, String> = emptyMap()

    @CallSuper
    override fun onDataCaptureEnabled() {
        if (journaled) {
            synchronized(reportLock) {
                declareAndStart()
            }
        } else if (captureStateOnCreation) {
            startStateCapture()
        }
    }

    @CallSuper
    override fun onPreSessionEnd() {
        if (journaled) {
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
        if (journaled) {
            return
        }
        synchronized(partStateLock) {
            partEnding = false
            createSessionStateSpan(currentState.get())
        }
    }

    /**
     * Judges one report against the value held and, if it changes that value or carries a count of dropped changes,
     * emits it as an update, all under [reportLock].
     */
    private fun report(
        text: String,
        generated: Boolean,
        timeMs: Long,
        reporterAttributes: Map<String, String>,
        droppedChanges: Int,
        typedValue: T?,
    ) {
        errorHandler.guardSdkCode(SdkErrorType.DataSourceDataCaptureFail) {
            synchronized(reportLock) {
                declareAndStart()
                if (timeMs < args.processStartTimeMs || timeMs > clock.now()) {
                    // an out-of-range timestamp is ignored and does not alter the held value, so reporting the same
                    // value again with a valid timestamp still counts as a change
                    telemetryService.trackAppliedLimit(STATE_CHANGE_TIME_LIMIT_TYPE, AppliedLimitType.DROP)
                    return@guardSdkCode
                }
                val value = StateValue(cutStateValue(text), generated)
                val previous = held
                val isChange = value != previous
                if (!isChange && droppedChanges <= 0) {
                    return@guardSdkCode
                }
                var attributes = emptyMap<String, String>()
                if (isChange) {
                    val leaving = if (previous != null) attributesOfValueBeingLeft(previous) else emptyMap()

                    // with changes dropped in between, what was gathered does not describe one value, so it is let go
                    if (droppedChanges <= 0) {
                        attributes = if (reporterAttributes.isEmpty()) leaving else leaving + reporterAttributes
                    }
                    held = value
                    typedValue?.let(currentState::set)
                }
                args.eventBus.emit(
                    StateUpdate.KEY,
                    StateUpdate(declaration, value, timeMs, attributes, droppedChanges.coerceAtLeast(0)),
                )
            }
        }
    }

    /**
     * Declares the state and gives it the value it starts with, once. Callers hold [reportLock], so the declaration
     * reaches whatever records state before the state's first update does.
     */
    private fun declareAndStart() {
        if (declared) {
            return
        }
        declared = true
        stateCaptureActive.set(true)
        args.eventBus.emit(StateDeclaration.KEY, declaration)
        val first = StateValue(cutStateValue(defaultValue.toString()), defaultValue is SystemStateValue)
        held = first
        args.eventBus.emit(StateUpdate.KEY, StateUpdate(declaration, first, clock.now(), emptyMap(), 0))
    }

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

/**
 * What a report refused for its time is counted under in the SDK's own telemetry.
 */
private const val STATE_CHANGE_TIME_LIMIT_TYPE = "state_change_time"
