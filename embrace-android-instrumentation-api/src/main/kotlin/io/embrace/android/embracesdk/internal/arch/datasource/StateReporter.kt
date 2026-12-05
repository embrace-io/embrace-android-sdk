package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.model.HostedStateReceiver
import io.embrace.android.embracesdk.internal.state.model.StateDeclaration
import io.embrace.android.embracesdk.internal.state.model.StateUpdate
import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.event.EventBus

/**
 * Reports one state to whatever records state, over the event bus: its declaration once, then an update for each
 * change of its value.
 *
 * It keeps the state's current value and alone decides whether a report changes it, for the data source's own reports
 * and a hosted SDK's alike. A report is judged and emitted under one lock, held until the handlers have returned:
 * without it, two racing reports could publish out of order and leave the stale one current.
 *
 * @param processStartTimeMs when the process started by the SDK's clock, which no report's time may precede
 * @param takesHostedReports whether a hosted SDK may report this state
 */
class StateReporter<T : Any>(
    name: String,
    changeLimit: Int,
    attributeKeys: List<String>,
    takesHostedReports: Boolean,
    private val source: ReportedState<T>,
    private val eventBus: EventBus,
    private val clock: Clock,
    private val telemetry: InternalTelemetryService,
    private val processStartTimeMs: Long,
) {

    private val lock = Any()

    private val declaration = StateDeclaration(
        name = name,
        changeLimit = changeLimit,
        attributeKeys = attributeKeys,
        hostedReports = if (takesHostedReports) HostedStateReceiver(::onHostedReport) else null,
    )

    private var captureStarted = false
    private var declared = false
    private var held: T? = null
    private var heldValue: StateValue? = null

    /**
     * Drops reported while the state had no value to report them with.
     */
    private var heldBackDrops = 0

    /**
     * The state's current value, or null until its first.
     */
    fun currentValue(): T? = synchronized(lock) { held }

    /**
     * Starts the state with [initial], timed now. When [initial] is empty, the state is instead
     * declared by the first later report that is not empty. Starting again does nothing.
     */
    fun start(initial: T) {
        val refused = synchronized(lock) {
            if (captureStarted) {
                return
            }
            captureStarted = true
            val text = source.textOf(initial)
            if (text.isEmpty()) {
                StateCount.HOSTED_VALUE
            } else {
                declare()
                change(initial, StateValue.of(text, source.isGenerated(initial)), clock.now(), reportedDrops = 0)
                null
            }
        }
        refused?.track(telemetry)
    }

    /**
     * Reports [value], which took effect at [timestampMs], for the data source itself.
     *
     * @param reportedDrops the count of changes its instrumentation missed since the last report
     */
    fun report(value: T, timestampMs: Long, reportedDrops: Int) {
        val refused = synchronized(lock) {
            when {
                !captureStarted -> StateCount.UNDECLARED_UPDATE
                else -> judge(value, source.textOf(value), source.isGenerated(value), timestampMs, reportedDrops)
            }
        }
        refused?.track(telemetry)
    }

    private fun onHostedReport(text: String, timestampMs: Long) {
        val refused = synchronized(lock) {
            // empty strings are rejected up front, ahead of the data source's own conversion
            val value = if (text.isEmpty()) null else source.hostedValueOf(text)
            when (value) {
                null -> StateCount.HOSTED_VALUE
                else -> judge(value, text, generated = false, timestampMs, reportedDrops = 0)
            }
        }
        refused?.track(telemetry)
    }

    /**
     * @return what the report is refused for, or null if it was taken
     */
    private fun judge(value: T, text: String, generated: Boolean, timestampMs: Long, reportedDrops: Int): StateCount? {
        val refused = when {
            text.isEmpty() -> StateCount.HOSTED_VALUE
            timestampMs < processStartTimeMs || timestampMs > clock.now() -> StateCount.CHANGE_TIME
            else -> null
        }
        if (refused != null) {
            // the changes were missed whatever is wrong with the report that says so
            deliverDrops(reportedDrops)
            return refused
        }
        if (!declared) {
            declare()
        }
        val stateValue = StateValue.of(text, generated)
        if (stateValue != heldValue) {
            change(value, stateValue, timestampMs, reportedDrops)
        } else if (reportedDrops > 0) {
            emit(stateValue, timestampMs, emptyMap(), reportedDrops)
        }
        return null
    }

    private fun change(value: T, stateValue: StateValue, timestampMs: Long, reportedDrops: Int) {
        // always collected, even if discarded below: collection is what resets the underlying counters
        val attributes = held?.let(source::attributesOfValueBeingLeft) ?: emptyMap()
        held = value
        heldValue = stateValue
        val drops = saturatingAdd(reportedDrops, heldBackDrops)
        heldBackDrops = 0
        // with changes missed in between, the attributes no longer describe one value
        emit(stateValue, timestampMs, if (drops > 0) emptyMap() else attributes, drops)
    }

    private fun deliverDrops(reportedDrops: Int) {
        if (reportedDrops <= 0) {
            return
        }
        val current = heldValue
        if (current != null) {
            emit(current, clock.now(), emptyMap(), reportedDrops)
        } else {
            heldBackDrops = saturatingAdd(heldBackDrops, reportedDrops)
        }
    }

    private fun declare() {
        declared = true
        eventBus.emit(StateDeclaration.KEY, declaration)
    }

    private fun emit(value: StateValue, timestampMs: Long, attributes: Map<String, String>, reportedDrops: Int) {
        eventBus.emit(StateUpdate.KEY, StateUpdate(declaration, value, timestampMs, attributes, reportedDrops))
    }

    private fun saturatingAdd(count: Int, added: Int): Int {
        val sum = count.toLong() + added.coerceAtLeast(0)
        return if (sum > Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
    }
}
