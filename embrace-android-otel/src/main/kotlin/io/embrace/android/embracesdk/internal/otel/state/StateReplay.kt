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

    private val emitContext: Context = rootContext().set(StateContextKeys.APP_ONLY_RECORD, true)

    override fun onJournalOpened(journal: StateJournal, opening: StateJournalRecord.Opening, snapshot: StateSnapshot) {
        if (opening.entries.isEmpty()) {
            return
        }
        // snapshots bypass the bound
        synchronized(lock) {
            waiting.addLast(PendingEvent(journal, opening, opening.seq, snapshot, null))
        }
    }

    override fun onChange(journal: StateJournal, change: StateJournalRecord.Change, snapshot: StateSnapshot, previous: StateEntry?) {
        val queued = synchronized(lock) {
            if (waiting.size >= maxWaitingEvents) {
                false
            } else {
                waiting.addLast(PendingEvent(journal, change, change.seq, snapshot, previous))
                true
            }
        }
        if (!queued) {
            telemetryService.trackAppliedLimit(StateDropCount.CHANGE_EVENT.telemetryName, AppliedLimitType.DROP)
        }
    }

    override fun onAppended(journal: StateJournal, record: StateJournalRecord) {
        val appendedUpTo = record.position()
        val schedule = synchronized(lock) {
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
            waiting.removeAll { it.journal === journal && !it.appended }
            claimDrain()
        }
        if (schedule) {
            scheduleDrain()
        }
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
        try {
            worker.submit(::drain)
        } catch (ignored: Exception) {
            // rejected during shutdown: pending events are dropped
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
     * An event waiting for its record's append and then for the worker. [position] orders the records a journal was handed.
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

    private companion object {
        const val MAX_WAITING_EVENTS = 1000
        const val EMB_TYPE_KEY = "emb.type"
        const val SEVERITY_TEXT = "INFO"
    }
}
