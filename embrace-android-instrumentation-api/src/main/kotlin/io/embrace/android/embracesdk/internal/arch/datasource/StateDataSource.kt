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
import io.embrace.android.embracesdk.internal.state.HostedStateReportReceiver
import io.embrace.android.embracesdk.internal.state.StateBusKeys
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateV2Constants
import io.embrace.android.embracesdk.internal.state.StateValidation
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Base [DataSource] to handle State updates in a unified way.
 *
 * When journal-backed state capture is active, updates are judged under this data source's lock
 * and published over the event bus to the central recorder without creating per-state spans.
 * Otherwise, v1 span-per-state behavior is preserved unchanged.
 */
abstract class StateDataSource<T : Any>(
    private val args: InstrumentationArgs,
    private val stateTypeFactory: (initialValue: T) -> SchemaType.State<T>,
    defaultValue: T,
    private val maxTransitions: Int = DEFAULT_MAX_TRANSITIONS,
) : SessionPartEndListener, SessionPartChangeListener, DataSourceImpl(
    args = args,
    limitStrategy = UpToLimitStrategy { maxTransitions },
    instrumentationName = "${stateTypeFactory(defaultValue).stateName}_state_data_source",
) {
    private val stateName: String = stateTypeFactory(defaultValue).stateName
    private val initialDefaultValue: T = defaultValue
    private val stateV2Enabled: Boolean = args.configService.isStateV2Active

    val stateAttributeKey: String = "emb.state.$stateName"

    /**
     * Attribute key under which the type of the current state value is stored when the state value is a system value.
     */
    val stateValueTypeAttributeKey: String = "$stateAttributeKey.value_type"

    /**
     * If true, state capture will begin when [onDataCaptureEnabled] is called. Otherwise, it will happen lazily when [onStateChange]
     * is first invoked using the new value as the initial state.
     */
    protected open val captureStateOnCreation: Boolean = true

    /**
     * Attribute keys this state's changes are declared to carry when journal-backed capture is active.
     */
    protected open val declaredAttributeKeys: List<String> = emptyList()

    /**
     * Whether hosted SDK layers may report updates into this state.
     */
    protected open val acceptsHostedReports: Boolean = false

    /**
     * Converts a non-empty hosted report text into a typed state value, or returns null if the text
     * is not a valid value for this state.
     */
    protected open fun parseHostedValue(text: String): T? = null

    private val currentState: AtomicReference<T> = AtomicReference(defaultValue)
    private val partStateToken: AtomicReference<SessionPartStateToken<T>?> = AtomicReference()
    private val unrecordedTransitions = AtomicReference(noUnrecordedTransitions)
    private val stateCaptureActive = AtomicBoolean(false)

    // v2 state guarded by v2Lock. Lock order is always v2Lock -> recorderLock.
    private val v2Lock = Any()
    private var v2CaptureStarted: Boolean = false
    private var v2Declared: Boolean = false
    private var v2Declaration: StateDeclaration? = null
    private var v2HasValue: Boolean = false
    private var v2CurrentRaw: T? = null
    private var v2CurrentCutText: String = ""
    private var v2CurrentIsSystem: Boolean = false
    private var v2HeldDrops: Int = 0

    /**
     * Held while state capture begins and while a part change takes or starts the part's state span.
     */
    private val partStateLock = Any()

    /**
     * Whether a part change has ended the part's state span and not yet started the next part's, guarded by [partStateLock].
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
        if (stateV2Enabled) {
            handleV2StateChange(newState, transitionTimeMs, transitionAttributes, droppedTransitions)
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
                val dropped = unrecordedTransitions.getAndSet(noUnrecordedTransitions)
                val transitionRecorded = currentStateToken.update(
                    newValue = newState,
                    transitionTimeMs = transitionTimeMs,
                    transitionAttributes = if (outgoingAttributes.isEmpty()) {
                        transitionAttributes
                    } else {
                        outgoingAttributes + transitionAttributes
                    },
                    unrecordedTransitions = dropped,
                )
                // If the transition was not recorded by the token, it means the associated session has ended.
                // Add that transition as occurring outside of a session and also add back unrecorded transitions we tried to record.
                if (!transitionRecorded) {
                    unrecordedTransitions.incrementCount(
                        notInSession = dropped.notInSession + 1,
                        droppedByInstrumentation = dropped.droppedByInstrumentation,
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
        if (stateV2Enabled) {
            startV2Capture()
            return
        }
        if (captureStateOnCreation) {
            startStateCapture()
        }
    }

    @CallSuper
    override fun onPreSessionEnd() {
        if (stateV2Enabled) {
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
        if (stateV2Enabled) {
            return
        }
        synchronized(partStateLock) {
            partEnding = false
            createSessionStateSpan(currentState.get())
        }
    }

    private fun startV2Capture() {
        var countToTrack: String? = null
        synchronized(v2Lock) {
            if (v2CaptureStarted) {
                return
            }
            v2CaptureStarted = true
            val rawText = initialDefaultValue.toString()
            if (rawText.isEmpty()) {
                countToTrack = StateV2Constants.LIMIT_HOSTED_VALUE
                return@synchronized
            }
            val declaration = createDeclarationLocked()
            val cutText = StateValidation.truncateStateValue(rawText)
            val isSystem = initialDefaultValue is SystemStateValue
            v2HasValue = true
            v2CurrentRaw = initialDefaultValue
            v2CurrentCutText = cutText
            v2CurrentIsSystem = isSystem
            currentState.set(initialDefaultValue)
            stateCaptureActive.set(true)
            args.eventBus.emit(
                StateBusKeys.UPDATE,
                StateUpdate(
                    declaration = declaration,
                    value = cutText,
                    isSystem = isSystem,
                    timestampMs = clock.now(),
                    attributes = emptyMap(),
                    droppedByInstrumentation = 0,
                ),
            )
        }
        countToTrack?.let { args.telemetryService.trackAppliedLimit(it, AppliedLimitType.DROP) }
    }

    private fun handleV2StateChange(
        newState: T,
        transitionTimeMs: Long,
        transitionAttributes: Map<String, String>,
        droppedTransitions: Int,
    ) {
        val drops = droppedTransitions.coerceAtLeast(0)
        val countToTrack = synchronized(v2Lock) {
            processV2StateChangeLocked(newState, transitionTimeMs, transitionAttributes, drops)
        }
        countToTrack?.let { args.telemetryService.trackAppliedLimit(it, AppliedLimitType.DROP) }
    }

    private fun processV2StateChangeLocked(
        newState: T,
        transitionTimeMs: Long,
        transitionAttributes: Map<String, String>,
        drops: Int,
    ): String? {
        if (!v2CaptureStarted) {
            return StateV2Constants.LIMIT_UNDECLARED_UPDATE
        }
        val rawText = newState.toString()
        if (rawText.isEmpty()) {
            deliverRefusedDropsLocked(drops, clock.now())
            return StateV2Constants.LIMIT_HOSTED_VALUE
        }
        val nowMs = clock.now()
        if (transitionTimeMs < args.processStartTimeMs || transitionTimeMs > nowMs) {
            deliverRefusedDropsLocked(drops, nowMs)
            return StateV2Constants.LIMIT_CHANGE_TIME
        }

        val cutText = StateValidation.truncateStateValue(rawText)
        val isSystem = newState is SystemStateValue
        if (!v2Declared) {
            declareWithFirstValueLocked(newState, cutText, isSystem, transitionTimeMs, drops)
            return null
        }

        val declaration = v2Declaration ?: return null
        if (v2HasValue && cutText == v2CurrentCutText && isSystem == v2CurrentIsSystem) {
            emitDropsIfPresentLocked(declaration, cutText, isSystem, transitionTimeMs, drops)
            return null
        }

        val outgoing = v2CurrentRaw?.let { outgoingValueAttributes(it) } ?: emptyMap()
        val attrs = if (drops > 0) emptyMap() else combineAttributes(outgoing, transitionAttributes)
        publishV2ChangeLocked(declaration, newState, cutText, isSystem, transitionTimeMs, attrs, drops)
        return null
    }

    private fun declareWithFirstValueLocked(
        newState: T,
        cutText: String,
        isSystem: Boolean,
        transitionTimeMs: Long,
        drops: Int,
    ) {
        val declaration = createDeclarationLocked()
        val totalDrops = StateValidation.saturatingAdd(v2HeldDrops, drops)
        v2HeldDrops = 0
        stateCaptureActive.set(true)
        publishV2ChangeLocked(declaration, newState, cutText, isSystem, transitionTimeMs, emptyMap(), totalDrops)
    }

    private fun emitDropsIfPresentLocked(
        declaration: StateDeclaration,
        cutText: String,
        isSystem: Boolean,
        transitionTimeMs: Long,
        drops: Int,
    ) {
        if (drops > 0) {
            args.eventBus.emit(
                StateBusKeys.UPDATE,
                StateUpdate(
                    declaration = declaration,
                    value = cutText,
                    isSystem = isSystem,
                    timestampMs = transitionTimeMs,
                    attributes = emptyMap(),
                    droppedByInstrumentation = drops,
                ),
            )
        }
    }

    private fun publishV2ChangeLocked(
        declaration: StateDeclaration,
        newState: T,
        cutText: String,
        isSystem: Boolean,
        timestampMs: Long,
        attributes: Map<String, String>,
        drops: Int,
    ) {
        v2HasValue = true
        v2CurrentRaw = newState
        v2CurrentCutText = cutText
        v2CurrentIsSystem = isSystem
        currentState.set(newState)
        args.eventBus.emit(
            StateBusKeys.UPDATE,
            StateUpdate(
                declaration = declaration,
                value = cutText,
                isSystem = isSystem,
                timestampMs = timestampMs,
                attributes = attributes,
                droppedByInstrumentation = drops,
            ),
        )
    }

    private fun handleHostedReport(value: String?, timestampMs: Long) {
        val countToTrack = synchronized(v2Lock) {
            processHostedReportLocked(value, timestampMs)
        }
        countToTrack?.let { args.telemetryService.trackAppliedLimit(it, AppliedLimitType.DROP) }
    }

    private fun processHostedReportLocked(value: String?, timestampMs: Long): String? {
        if (!v2CaptureStarted || !v2Declared) {
            return StateV2Constants.LIMIT_UNDECLARED_UPDATE
        }
        val parsed = parseValidHostedValue(value) ?: return StateV2Constants.LIMIT_HOSTED_VALUE
        val nowMs = clock.now()
        if (timestampMs < args.processStartTimeMs || timestampMs > nowMs) {
            return StateV2Constants.LIMIT_CHANGE_TIME
        }
        val cutText = StateValidation.truncateStateValue(parsed.toString())
        val declaration = v2Declaration ?: return null
        if (v2HasValue && cutText == v2CurrentCutText && !v2CurrentIsSystem) {
            return null
        }
        val outgoing = v2CurrentRaw?.let { outgoingValueAttributes(it) } ?: emptyMap()
        publishV2ChangeLocked(declaration, parsed, cutText, isSystem = false, timestampMs, outgoing, drops = 0)
        return null
    }

    private fun parseValidHostedValue(value: String?): T? {
        if (value.isNullOrEmpty()) {
            return null
        }
        val parsed = parseHostedValue(value) ?: return null
        return parsed.takeIf { it.toString().isNotEmpty() }
    }

    private fun createDeclarationLocked(): StateDeclaration {
        val receiver = if (acceptsHostedReports) {
            HostedStateReportReceiver(::handleHostedReport)
        } else {
            null
        }
        val declaration = StateDeclaration(
            name = stateName,
            maxChangesPerPart = maxTransitions,
            attributeKeys = declaredAttributeKeys,
            hostedReportReceiver = receiver,
        )
        v2Declaration = declaration
        v2Declared = true
        args.eventBus.emit(StateBusKeys.DECLARATION, declaration)
        return declaration
    }

    private fun deliverRefusedDropsLocked(drops: Int, nowMs: Long) {
        if (drops <= 0) {
            return
        }
        val declaration = v2Declaration
        if (v2HasValue && declaration != null) {
            args.eventBus.emit(
                StateBusKeys.UPDATE,
                StateUpdate(
                    declaration = declaration,
                    value = v2CurrentCutText,
                    isSystem = v2CurrentIsSystem,
                    timestampMs = nowMs,
                    attributes = emptyMap(),
                    droppedByInstrumentation = drops,
                ),
            )
        } else {
            v2HeldDrops = StateValidation.saturatingAdd(v2HeldDrops, drops)
        }
    }

    private fun combineAttributes(
        outgoing: Map<String, String>,
        supplied: Map<String, String>,
    ): Map<String, String> = when {
        outgoing.isEmpty() -> supplied
        supplied.isEmpty() -> outgoing
        else -> LinkedHashMap<String, String>(outgoing.size + supplied.size).apply {
            putAll(outgoing)
            supplied.forEach { (key, value) ->
                if (!containsKey(key)) {
                    put(key, value)
                }
            }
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

private const val DEFAULT_MAX_TRANSITIONS = 100
