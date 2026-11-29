package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkWrapper
import io.embrace.android.embracesdk.internal.state.JournalRecord
import io.embrace.android.embracesdk.internal.state.JournalTicket
import io.embrace.android.embracesdk.internal.state.StateNames
import io.embrace.android.embracesdk.internal.state.StateReplay
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.logging.SeverityNumber
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Replays journal contents as log events for app-supplied processors and exporters only: a change event for each change and a
 * snapshot event for each session part that opens with a value.
 *
 * Events are only queued under the recorder's lock. A dedicated [worker] emits them one at a time in sequence order, and never
 * before the matching journal record is appended. At most [maxWaiting] change events can be queued, and further change events are
 * dropped. Snapshot events are never dropped.
 */
class StateReplayEmitter(
    private val worker: BackgroundWorker,
    private val otelSupplier: () -> OtelSdkWrapper,
    private val clock: Clock,
    private val processIdentifierSupplier: () -> String,
    private val rendering: StateRendering,
    private val maxWaiting: Int = MAX_WAITING_EVENTS,
) : StateReplay {

    private class Pending(
        val ticket: JournalTicket,
        val isChange: Boolean,
        val emit: () -> Unit,
    )

    private val lock = Any()
    private val pending = ArrayDeque<Pending>()
    private var waitingChanges = 0
    private val scheduled = AtomicBoolean(false)

    override fun onPartOpen(ticket: JournalTicket, startMs: Long, snapshot: StateSnapshot) {
        enqueue(Pending(ticket, false) { emitSnapshot(startMs, snapshot) })
    }

    override fun onChange(
        ticket: JournalTicket,
        change: JournalRecord.Change,
        previous: StateValue?,
        snapshot: StateSnapshot,
    ): Boolean {
        synchronized(lock) {
            if (waitingChanges >= maxWaiting) {
                return false
            }
            waitingChanges++
            pending.addLast(Pending(ticket, true) { emitChange(change, previous, snapshot) })
        }
        schedule()
        return true
    }

    /**
     * Called when the journal writer makes progress, so events whose records are now appended can be emitted.
     */
    fun onJournalProgress() {
        schedule()
    }

    private fun enqueue(item: Pending) {
        synchronized(lock) { pending.addLast(item) }
        schedule()
    }

    private fun schedule() {
        if (scheduled.compareAndSet(false, true)) {
            worker.submit {
                scheduled.set(false)
                emitReady()
            }
        }
    }

    /**
     * Emits, in order, every event at the head of the queue whose append has completed. An event whose record was refused is
     * skipped, since the journal has no such change. An event that fails to emit is skipped without blocking later ones.
     */
    private fun emitReady() {
        while (true) {
            val next = synchronized(lock) {
                val head = pending.peekFirst() ?: return
                if (head.ticket.outcome == JournalTicket.PENDING) return
                pending.removeFirst()
                if (head.isChange) waitingChanges--
                head
            }
            if (next.ticket.outcome == JournalTicket.APPENDED) {
                try {
                    next.emit()
                } catch (ignored: Throwable) {
                }
            }
        }
    }

    private fun emitChange(change: JournalRecord.Change, previous: StateValue?, snapshot: StateSnapshot) {
        emit(StateNames.CHANGE_EVENT_NAME, change.timeMs) {
            // set the change's own attributes first so the SDK's attributes win on a key clash
            change.attributes.forEach { (key, value) -> setStringAttribute(key, value) }
            commonAttributes(change.seq)
            setStringAttribute(StateNames.NAME, change.name)
            setValue(StateNames.NEW_VALUE, StateNames.NEW_VALUE_TYPE, change.value)
            if (previous != null) {
                setValue(StateNames.PREVIOUS_VALUE, StateNames.PREVIOUS_VALUE_TYPE, previous)
            }
            if (rendering == StateRendering.VERBOSE) {
                snapshot.plain.forEach { (key, value) -> setStringAttribute(key, value) }
            }
        }
    }

    private fun emitSnapshot(startMs: Long, snapshot: StateSnapshot) {
        emit(StateNames.SNAPSHOT_EVENT_NAME, startMs) {
            commonAttributes(snapshot.seq)
            snapshot.plain.forEach { (key, value) -> setStringAttribute(key, value) }
        }
    }

    private fun emit(eventName: String, timeMs: Long, attributes: AttributesMutator.() -> Unit) {
        val otel = otelSupplier()
        otel.sdkLogger.emit(
            body = null,
            eventName = eventName,
            timestamp = TimeUnit.MILLISECONDS.toNanos(timeMs),
            observedTimestamp = TimeUnit.MILLISECONDS.toNanos(clock.now()),
            context = appOnlyRecordContext(otel.openTelemetryKotlin.context.root()),
            severityNumber = SeverityNumber.INFO,
            severityText = "INFO",
            attributes = attributes,
        )
    }

    private fun AttributesMutator.commonAttributes(seq: Long) {
        setStringAttribute(EmbType.State.key, EmbType.State.value)
        setLongAttribute(StateNames.SEQ, seq)
        setStringAttribute(StateNames.ENTITY_TYPE, StateNames.ENTITY_TYPE_PROCESS)
        setStringAttribute(StateNames.ENTITY_ID, processIdentifierSupplier())
    }

    private fun AttributesMutator.setValue(key: String, typeKey: String, value: StateValue) {
        setStringAttribute(key, value.text)
        if (value.system) {
            setStringAttribute(typeKey, StateNames.SYSTEM)
        }
    }

    companion object {
        const val MAX_WAITING_EVENTS: Int = 1000
    }
}
