package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.StateDropCount
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.journal.StateAppendListener
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.replay.StateReplaySink
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.rootContext
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import java.util.WeakHashMap

/**
 * Emits a log record for each recorded change and part opening, for the app's own log processors and exporters only. A record
 * is held back until the journal reports it appended, and records are emitted in sequence order on a dedicated worker.
 */
class StateReplay(
    private val loggerProvider: () -> Logger,
    private val worker: BackgroundWorker,
    private val processIdentifierProvider: () -> String,
    private val verbose: Boolean,
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
    private val maxWaitingEvents: Int = MAX_WAITING_EVENTS,
) : StateReplaySink, StateAppendListener {

    private val lock = Any()

    // guarded by lock, in the order the recorder handed the records over
    private val waiting = ArrayDeque<PendingEvent>()

    // guarded by lock
    private var drainScheduled = false

    // guarded by lock. The worker can append a record before the recorder hands this its event, so each journal's progress is
    // kept to settle an event that arrives late. Weak keys let an ended part's journal go.
    private val progress = WeakHashMap<StateJournal, JournalProgress>()

    private val emitContext: Context = rootContext().set(StateContextKeys.APP_ONLY_RECORD, true)

    override fun onJournalOpened(journal: StateJournal, opening: StateJournalRecord.Opening, snapshot: StateSnapshot) {
        if (opening.entries.isEmpty()) {
            return
        }
        // snapshots bypass the bound
        val schedule = synchronized(lock) {
            enqueue(PendingEvent(journal, opening, opening.seq, snapshot, null))
        }
        if (schedule) {
            scheduleDrain()
        }
    }

    override fun onChange(journal: StateJournal, change: StateJournalRecord.Change, snapshot: StateSnapshot, previous: StateEntry?) {
        var queued = true
        val schedule = synchronized(lock) {
            if (waiting.size >= maxWaitingEvents) {
                queued = false
                false
            } else {
                enqueue(PendingEvent(journal, change, change.seq, snapshot, previous))
            }
        }
        if (!queued) {
            telemetryService.trackAppliedLimit(StateDropCount.CHANGE_EVENT.telemetryName, AppliedLimitType.DROP)
        }
        if (schedule) {
            scheduleDrain()
        }
    }

    override fun onAppended(journal: StateJournal, record: StateJournalRecord) {
        val appendedUpTo = record.position()
        val schedule = synchronized(lock) {
            val journalProgress = progress.getOrPut(journal, ::JournalProgress)
            journalProgress.appendedThrough = maxOf(journalProgress.appendedThrough, appendedUpTo)
            // a journal's events wait in the order of its records, so the first one past this record ends the walk
            waiting.asSequence()
                .filter { it.journal === journal && !it.appended }
                .takeWhile { it.position <= appendedUpTo }
                .forEach { it.appended = true }
            claimDrain()
        }
        if (schedule) {
            scheduleDrain()
        }
    }

    override fun onStopped(journal: StateJournal) {
        val schedule = synchronized(lock) {
            progress.getOrPut(journal, ::JournalProgress).stopped = true
            waiting.removeAll { it.journal === journal && !it.appended }
            claimDrain()
        }
        if (schedule) {
            scheduleDrain()
        }
    }

    // must be called holding lock. An event of a stopped journal is dropped uncounted, as onStopped drops those already waiting.
    private fun enqueue(event: PendingEvent): Boolean {
        val journalProgress = progress[event.journal]
        if (journalProgress?.stopped == true) {
            return false
        }
        event.appended = journalProgress != null && event.position <= journalProgress.appendedThrough
        waiting.addLast(event)
        return claimDrain()
    }

    // must be called holding lock
    private fun claimDrain(): Boolean {
        if (drainScheduled || waiting.firstOrNull()?.appended != true) {
            return false
        }
        drainScheduled = true
        return true
    }

    private fun scheduleDrain() {
        // after shutdown the SDK's pool returns a canceled task instead of throwing, so check for that too
        val rejected = try {
            worker.submit(::drain).isCancelled
        } catch (ignored: Exception) {
            true
        }
        if (rejected) {
            synchronized(lock) {
                drainScheduled = false
            }
        }
    }

    private fun drain() {
        while (true) {
            val event = synchronized(lock) {
                if (waiting.firstOrNull()?.appended == true) {
                    waiting.removeFirst()
                } else {
                    drainScheduled = false
                    null
                }
            } ?: return
            emit(event)
        }
    }

    private fun emit(event: PendingEvent) {
        try {
            when (val record = event.record) {
                is StateJournalRecord.Change -> emitChange(record, event.snapshot, event.previous)
                is StateJournalRecord.Opening -> emitSnapshot(record, event.snapshot)
                else -> Unit
            }
        } catch (exc: Throwable) {
            telemetryService.trackAppliedLimit(StateDropCount.CHANGE_EVENT.telemetryName, AppliedLimitType.DROP)
            errorHandler.trackSdkError(SdkErrorType.StateChangeEventFail, exc)
        }
    }

    private fun emitChange(change: StateJournalRecord.Change, snapshot: StateSnapshot, previous: StateEntry?) {
        emitRecord(StateAttributeKeys.CHANGE_EVENT_NAME, change.timeMs) {
            // the change's own attributes go first so that the SDK's value wins on a shared key
            change.attributes.forEach { (key, value) -> setStringAttribute(key, value) }
            setCommonAttributes(change.seq)
            setStringAttribute(StateAttributeKeys.NAME, change.name)
            setStringAttribute(StateAttributeKeys.NEW_VALUE, change.value)
            if (change.generated) {
                setStringAttribute(StateAttributeKeys.NEW_VALUE_TYPE, StateAttributeKeys.SYSTEM_VALUE_TYPE)
            }
            if (previous != null) {
                setStringAttribute(StateAttributeKeys.PREVIOUS_VALUE, previous.value)
                if (previous.generated) {
                    setStringAttribute(StateAttributeKeys.PREVIOUS_VALUE_TYPE, StateAttributeKeys.SYSTEM_VALUE_TYPE)
                }
            }
            if (verbose) {
                snapshot.plain.forEach { (key, value) -> setStringAttribute(key, value) }
            }
        }
    }

    private fun emitSnapshot(opening: StateJournalRecord.Opening, snapshot: StateSnapshot) {
        emitRecord(StateAttributeKeys.SNAPSHOT_EVENT_NAME, opening.startTimeMs) {
            setCommonAttributes(opening.seq)
            snapshot.plain.forEach { (key, value) -> setStringAttribute(key, value) }
        }
    }

    private fun AttributesMutator.setCommonAttributes(seq: Long) {
        setStringAttribute(EMB_TYPE_KEY, StateAttributeKeys.TELEMETRY_TYPE_STATE)
        setLongAttribute(StateAttributeKeys.SEQ, seq)
        setStringAttribute(StateAttributeKeys.ENTITY_TYPE, StateAttributeKeys.ENTITY_TYPE_PROCESS)
        setStringAttribute(StateAttributeKeys.ENTITY_ID, processIdentifierProvider())
    }

    private inline fun emitRecord(eventName: String, timeMs: Long, crossinline attributes: AttributesMutator.() -> Unit) {
        loggerProvider().emit(
            body = null,
            eventName = eventName,
            timestamp = timeMs.millisToNanos(),
            // zero has the logger read its clock, so the observed time is when the event is made
            observedTimestamp = 0,
            context = emitContext,
            severityNumber = SeverityNumber.INFO,
            severityText = SEVERITY_TEXT,
        ) {
            attributes()
        }
    }

    private fun StateJournalRecord.position(): Long = when (this) {
        is StateJournalRecord.Opening -> seq
        is StateJournalRecord.Change -> seq
        is StateJournalRecord.Limit -> seq
        is StateJournalRecord.Close -> lastSeq
    }

    /**
     * An event queued until its record is appended and a worker is free to emit it. [position] orders the records a journal was handed.
     */
    private class PendingEvent(
        val journal: StateJournal,
        val record: StateJournalRecord,
        val position: Long,
        val snapshot: StateSnapshot,
        val previous: StateEntry?,
    ) {
        var appended: Boolean = false
    }

    /**
     * How far a journal's records have been appended, and whether it stopped.
     */
    private class JournalProgress {
        var appendedThrough: Long = Long.MIN_VALUE
        var stopped: Boolean = false
    }

    private companion object {
        const val MAX_WAITING_EVENTS = 1000
        const val EMB_TYPE_KEY = "emb.type"
        const val SEVERITY_TEXT = "INFO"
    }
}
