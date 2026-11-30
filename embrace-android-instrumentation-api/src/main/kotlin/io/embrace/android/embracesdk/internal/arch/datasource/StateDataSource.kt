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
import io.embrace.android.embracesdk.internal.state.StateCounts
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.cutStateText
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
 * Where the newer state model is on, none of that applies. The data source holds no span: it declares its state once as capture
 * starts, gives it a value straight away, and from then on emits an update for every report that changes the value. Whatever
 * records those updates is reached over the event bus only.
 */
abstract class StateDataSource<T : Any>(
    private val args: InstrumentationArgs,
    private val stateTypeFactory: (initialValue: T) -> SchemaType.State<T>,
    private val defaultValue: T,
    maxTransitions: Int = DEFAULT_MAX_TRANSITIONS,

    /**
     * The only attribute keys a change of this state carries under the newer state model.
     */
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
     * The name of the state this data source reports.
     */
    val stateName: String = stateTypeFactory(defaultValue).stateName

    /**
     * Whether this data source reports through the newer state model, which is decided once for the process.
     */
    protected val journaled: Boolean = args.configService.stateV2Enabled

    /**
     * What this data source declares its state as. Whether it is the declaration that stands is for whoever records states to say.
     */
    internal val declaration = StateDeclaration(stateName, maxTransitions, changeAttributeKeys)

    /**
     * Held for the whole of a report under the newer state model, from reading the value held to the update having been handled,
     * so that the last update emitted is always the value this data source holds.
     */
    private val reportLock = Any()

    // the three fields below are guarded by reportLock
    private var declared = false
    private var heldText: String? = null
    private var heldGenerated = false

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
            report(newState, transitionTimeMs, transitionAttributes, droppedTransitions)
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
     * Return the attributes that represent the current state value, i.e. the literal value and type, if applicable. Under the newer
     * state model there are none: telemetry is stamped from what the recorder of the updates holds instead.
     */
    fun currentStateAttributes(): Map<String, Any> {
        if (journaled) {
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

    /**
     * Whether this state takes values reported by a hosted SDK.
     */
    protected open val takesHostedReports: Boolean = false

    /**
     * The value of this state that [text], reported by a hosted SDK, stands for, or null if no value can be made of that text.
     * Only asked of a state that takes hosted reports.
     */
    protected open fun hostedValue(text: String): T? = null

    /**
     * Takes a value reported by a hosted SDK at [timeMs] on the SDK clock, and judges it exactly as a report of this data
     * source's own. Returns false if this state takes no hosted reports or has not been declared yet. A text that no value can
     * be made of is this state's own to turn down: it is counted here and true is returned.
     */
    fun onHostedReport(text: String, timeMs: Long): Boolean {
        if (!journaled || !takesHostedReports) {
            return false
        }
        val value = hostedValue(text)
        synchronized(reportLock) {
            if (!declared) {
                return false
            }
            // an unusable text takes precedence over a bad time when counting
            if (value == null) {
                telemetryService.trackAppliedLimit(StateCounts.HOSTED_VALUE, AppliedLimitType.DROP)
            } else {
                report(value, timeMs, emptyMap(), 0)
            }
        }
        return true
    }

    @CallSuper
    override fun onDataCaptureEnabled() {
        if (journaled) {
            synchronized(reportLock) { declare() }
            return
        }
        if (captureStateOnCreation) {
            startStateCapture()
        }
    }

    /**
     * Declares the state and gives it the value it starts with, unless that has already been done.
     */
    private fun declare() {
        if (declared) {
            return
        }
        declared = true
        stateCaptureActive.set(true)
        args.eventBus.emit(StateDeclaration.KEY, declaration)
        val text = cutStateText(defaultValue.toString())
        val generated = defaultValue is SystemStateValue
        heldText = text
        heldGenerated = generated
        args.eventBus.emit(StateUpdate.KEY, StateUpdate(declaration, text, generated, clock.now()))
    }

    private fun report(newState: T, timeMs: Long, attributes: Map<String, String>, droppedChanges: Int) {
        synchronized(reportLock) {
            if (!declared) {
                // the state does not exist until capture has started and declared it, so there is nothing to report into yet
                telemetryService.trackAppliedLimit(StateCounts.UNDECLARED_UPDATE, AppliedLimitType.DROP)
                return
            }
            val now = clock.now()
            if (timeMs < args.processStartTimeMs || timeMs > now) {
                // a time the SDK clock could not have produced. Nothing of the report is taken but its count of dropped changes,
                // which is passed on with the value already held so that it reads as nothing but a count
                telemetryService.trackAppliedLimit(StateCounts.TIME_OUT_OF_RANGE, AppliedLimitType.DROP)
                if (droppedChanges > 0) {
                    emitHeld(now, droppedChanges)
                }
                return
            }
            val text = cutStateText(newState.toString())
            val generated = newState is SystemStateValue
            if (text == heldText && generated == heldGenerated) {
                if (droppedChanges > 0) {
                    emitHeld(timeMs, droppedChanges)
                }
                return
            }

            // collecting what is known about the value being left also resets it, so it is only done for a change
            val outgoing = outgoingValueAttributes(currentState.getAndSet(newState))
            heldText = text
            heldGenerated = generated
            val kept = when {
                // with changes missing in between, what was collected no longer describes a single value
                droppedChanges > 0 -> emptyMap()
                outgoing.isEmpty() -> attributes
                else -> outgoing + attributes
            }
            args.eventBus.emit(
                StateUpdate.KEY,
                StateUpdate(declaration, text, generated, timeMs, kept, droppedChanges.coerceAtLeast(0)),
            )
        }
    }

    private fun emitHeld(timeMs: Long, droppedChanges: Int) {
        val text = heldText ?: return
        args.eventBus.emit(
            StateUpdate.KEY,
            StateUpdate(declaration, text, heldGenerated, timeMs, droppedChanges = droppedChanges),
        )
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
private const val DEFAULT_MAX_TRANSITIONS = StateDeclaration.DEFAULT_MAX_CHANGES_IN_PART
