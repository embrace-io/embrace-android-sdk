package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.journal.ChangeRecord
import io.embrace.android.embracesdk.internal.state.journal.JournalWriter
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.rootContext
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Turns the journal's records into log records for an app's own log processors and exporters.
 *
 * The recorder only queues here. A worker used for nothing else emits the queued events one at a time, in the order of the
 * sequence, and never before the journal holds the event's record. At most [maxWaiting] events wait; a change event that
 * finds that many waiting is left out and counted, while a snapshot event always queues.
 */
class StateReplay(
    private val worker: BackgroundWorker,
    private val loggerProvider: () -> Logger,
    private val clock: Clock,
    private val counter: StateCounter,
    private val errorHandler: ErrorHandler,
    private val processIdentifier: String,
    private val verbose: Boolean,
    private val maxWaiting: Int = MAX_WAITING,
) : StateRecorder.ReplaySink {

    private sealed class Event(val writer: JournalWriter, val ordinal: Long)

    private class SnapshotEvent(
        writer: JournalWriter,
        ordinal: Long,
        val partStartMs: Long,
        val snapshot: StateSnapshot,
    ) : Event(writer, ordinal)

    private class ChangeEvent(
        writer: JournalWriter,
        ordinal: Long,
        val change: ChangeRecord,
        val snapshot: StateSnapshot,
        val previous: StateValue?,
    ) : Event(writer, ordinal)

    private val queueLock = Any()
    private val queue = ArrayDeque<Event>()
    private val drainScheduled = AtomicBoolean(false)

    override fun onPartOpened(writer: JournalWriter, ordinal: Long, partStartMs: Long, snapshot: StateSnapshot) {
        synchronized(queueLock) {
            queue.addLast(SnapshotEvent(writer, ordinal, partStartMs, snapshot))
        }
    }

    override fun onChange(
        writer: JournalWriter,
        ordinal: Long,
        change: ChangeRecord,
        snapshot: StateSnapshot,
        previous: StateValue?,
    ) {
        val leftOut = synchronized(queueLock) {
            if (queue.size >= maxWaiting) {
                true
            } else {
                queue.addLast(ChangeEvent(writer, ordinal, change, snapshot, previous))
                false
            }
        }
        if (leftOut) {
            counter.count(StateCounter.CHANGE_EVENT)
        }
    }

    /**
     * Called by a journal writer after it appended records or stopped. Asks the worker to emit whatever is now ready.
     */
    fun onJournalProgress(@Suppress("UNUSED_PARAMETER") writer: JournalWriter) {
        if (drainScheduled.compareAndSet(false, true)) {
            try {
                worker.submit(::drain)
            } catch (ignored: Throwable) {
                drainScheduled.set(false)
            }
        }
    }

    /** The number of events waiting. For tests. */
    val waiting: Int get() = synchronized(queueLock) { queue.size }

    private fun drain() {
        drainScheduled.set(false)
        while (true) {
            val next = synchronized(queueLock) {
                val head = queue.firstOrNull() ?: return
                when {
                    head.writer.appendedOrdinal >= head.ordinal -> queue.removeFirst()
                    head.writer.stopped -> {
                        // the journal stopped before this record was written: no event may show it
                        queue.removeFirst()
                        null
                    }
                    else -> return
                }
            } ?: continue
            emit(next)
        }
    }

    private fun emit(event: Event) {
        try {
            when (event) {
                is SnapshotEvent -> emitSnapshot(event)
                is ChangeEvent -> emitChange(event)
            }
        } catch (exc: Throwable) {
            counter.count(StateCounter.CHANGE_EVENT)
            errorHandler.trackSdkError(SdkErrorType.StateReplayEmitFail, exc)
        }
    }

    private fun emitSnapshot(event: SnapshotEvent) {
        val snapshot = event.snapshot
        emitRecord(StateAttributes.SNAPSHOT_EVENT_NAME, event.partStartMs) {
            common(snapshot.seq)
            values(snapshot)
        }
    }

    private fun emitChange(event: ChangeEvent) {
        val change = event.change
        emitRecord(StateAttributes.CHANGE_EVENT_NAME, change.timeMs) {
            change.attributes.forEach { (key, value) -> setStringAttribute(key, value) }
            common(change.seq)
            setStringAttribute(StateAttributes.NAME, change.name)
            setStringAttribute(StateAttributes.NEW_VALUE, change.value.text)
            if (change.value.generated) {
                setStringAttribute(StateAttributes.NEW_VALUE_TYPE, StateAttributes.SYSTEM)
            }
            event.previous?.let { previous ->
                setStringAttribute(StateAttributes.PREVIOUS_VALUE, previous.text)
                if (previous.generated) {
                    setStringAttribute(StateAttributes.PREVIOUS_VALUE_TYPE, StateAttributes.SYSTEM)
                }
            }
            if (verbose) {
                values(event.snapshot)
            }
        }
    }

    private fun AttributesMutator.common(seq: Long) {
        setStringAttribute("emb.type", "state")
        setLongAttribute(StateAttributes.SEQ, seq)
        setStringAttribute(StateAttributes.ENTITY_TYPE, StateAttributes.ENTITY_TYPE_PROCESS)
        setStringAttribute(StateAttributes.ENTITY_ID, processIdentifier)
    }

    private fun AttributesMutator.values(snapshot: StateSnapshot) {
        val plain = snapshot.plainAttributes()
        var i = 0
        while (i < plain.size) {
            setStringAttribute(plain[i], plain[i + 1])
            i += 2
        }
    }

    private fun emitRecord(eventName: String, timeMs: Long, attributes: AttributesMutator.() -> Unit) {
        loggerProvider().emit(
            body = null,
            eventName = eventName,
            timestamp = TimeUnit.MILLISECONDS.toNanos(timeMs),
            observedTimestamp = TimeUnit.MILLISECONDS.toNanos(clock.now()),
            context = rootContext().set(StateOtel.REPLAY_KEY, true),
            severityNumber = SeverityNumber.INFO,
            severityText = "INFO",
            attributes = attributes,
        )
    }

    companion object {
        const val MAX_WAITING: Int = 1000
    }
}
