package io.embrace.android.embracesdk.internal.arch.datasource

import androidx.annotation.CallSuper
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.SessionPartChangeListener
import io.embrace.android.embracesdk.internal.arch.SessionPartEndListener
import io.embrace.android.embracesdk.internal.arch.limits.UpToLimitStrategy
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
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
 */
abstract class StateDataSource<T : Any>(
    private val args: InstrumentationArgs,
    private val stateTypeFactory: (initialValue: T) -> SchemaType.State<T>,
    private val defaultValue: T,
    private val maxTransitions: Int = DEFAULT_MAX_TRANSITIONS,
    private val declaredAttributeKeys: List<String> = emptyList(),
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
     * Set as capture starts when state is recorded by the recorder, in which case this data source holds no span and does
     * nothing at a session part boundary.
     */
    @Volatile
    private var reporter: StateReporter<T>? = null

    private val reporterStartLock = Any()

    /**
     * The value a hosted SDK's report of [value] stands for, or null if this state takes no hosted report.
     */
    protected open fun hostedValue(value: String): T? = null

    /**
     * Whether this state takes reports from a hosted SDK.
     */
    protected open val takesHostedReports: Boolean = false

    /**
     * Whether this data source reports to the recorder rather than recording a span for each state.
     */
    protected val reportsToRecorder: Boolean
        get() = reporter != null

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
        reporter?.let {
            it.report(newState, transitionTimeMs, transitionAttributes, droppedTransitions)
            return
        }
        if (!stateCaptureActive.get()) {
            if (args.eventBus.currentState(StateRecordingMode.KEY) != null) {
                // with state recorded, a state exists from the declaration its capture makes as it starts, so a report
                // before that is for no state at all
                telemetryService.trackAppliedLimit(UNDECLARED_UPDATE, AppliedLimitType.DROP)
                return
            }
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
    fun getCurrentStateValue(): T = reporter?.current ?: currentState.get()

    /**
     * Return the attributes that represent the current state value, i.e. the literal value and type, if applicable.
     */
    fun currentStateAttributes(): Map<String, Any> {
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
        val mode = args.eventBus.currentState(StateRecordingMode.KEY)
        if (mode != null) {
            startReporting(mode)
            return
        }
        if (captureStateOnCreation) {
            startStateCapture()
        }
    }

    /**
     * Declares the state and reports its first value, once: a repeated start would only re-declare a name the recorder
     * already holds, so the first start's reporter stays.
     */
    private fun startReporting(mode: StateRecordingMode) = synchronized(reporterStartLock) {
        if (reporter == null) {
            val stateName = stateTypeFactory(defaultValue).stateName
            val declaration = StateDeclaration(
                name = stateName,
                changeLimit = maxTransitions,
                attributeKeys = declaredAttributeKeys,
                hostedReports = if (takesHostedReports) HostedStateReceiver(::onHostedReport) else null,
            )
            StateReporter(
                eventBus = args.eventBus,
                declaration = declaration,
                mode = mode,
                clock = clock,
                telemetryService = telemetryService,
                leavingAttributes = ::outgoingValueAttributes,
            ).also {
                reporter = it
                it.start(defaultValue)
            }
        }
    }

    private fun onHostedReport(value: String, timeMs: Long) {
        val current = reporter
        if (current == null) {
            telemetryService.trackAppliedLimit(UNDECLARED_UPDATE, AppliedLimitType.DROP)
            return
        }
        // converting runs before StateReporter checks the timestamp, so a failed conversion is all that gets counted
        val state = hostedValue(value)
        if (state == null) {
            telemetryService.trackAppliedLimit(HOSTED_VALUE, AppliedLimitType.DROP)
            return
        }
        current.report(state, timeMs, emptyMap(), 0)
    }

    @CallSuper
    override fun onPreSessionEnd() {
        synchronized(partStateLock) {
            partEnding = true
            partStateToken.getAndSet(null)
        }?.apply {
            end(unrecordedTransitions.getAndSet(noUnrecordedTransitions))
        }
    }

    @CallSuper
    override fun onPostSessionChange() {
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
private const val DEFAULT_MAX_TRANSITIONS = 100

/**
 * The telemetry name the recorder also uses for updates that name no declared state.
 */
private const val UNDECLARED_UPDATE = "state_undeclared_update"

/**
 * Telemetry name for hosted text that [hostedValue] cannot convert.
 */
private const val HOSTED_VALUE = "state_hosted_value"
