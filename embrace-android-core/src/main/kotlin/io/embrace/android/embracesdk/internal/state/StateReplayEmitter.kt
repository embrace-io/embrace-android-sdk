package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.state.OtelContextKeys
import io.embrace.android.embracesdk.internal.state.journal.JournalChangeData
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecordHandle
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecordSettlement
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.context.rootContext
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.semconv.LogAttributes
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lock-free replay queue that emits `emb.app.state.change` and `emb.app.state.snapshot` log records
 * to external OpenTelemetry log receivers on a dedicated single-threaded worker, strictly in
 * sequence order and only after each record's journal append has succeeded.
 */
class StateReplayEmitter(
    private val worker: BackgroundWorker,
    private val loggerProvider: Provider<Logger>,
    private val processIdentifierProvider: Provider<String>,
    private val renderingProvider: Provider<StateRendering>,
    private val clock: Clock,
    private val errorHandler: ErrorHandler,
    private val telemetryService: InternalTelemetryService,
    private val maxWaitingEvents: Int = StateV2Constants.MAX_WAITING_REPLAY_EVENTS,
) : StateReplaySink {
    private val queue = ConcurrentLinkedQueue<ReplayTicket>()
    private val waitingCount = AtomicInteger(0)
    private val draining = AtomicBoolean(false)
    private val drainRunnable = Runnable(::drain)

    /**
     * Queues a session-part snapshot event. Snapshots are never dropped for [maxWaitingEvents],
     * though they do count toward the waiting total while queued.
     */
    override fun enqueueSnapshot(
        partStartTimeMs: Long,
        snapshot: StateSnapshot,
        journalHandle: StateJournalRecordHandle,
    ) {
        waitingCount.incrementAndGet()
        queue.add(ReplayTicket.Snapshot(partStartTimeMs, snapshot, journalHandle))
        journalHandle.onSettled(::scheduleDrain)
    }

    /**
     * Attempts to queue a change event. Returns false without queueing when at least
     * [maxWaitingEvents] events are already waiting; the caller reports the drop count after
     * releasing its own lock.
     */
    override fun enqueueChange(
        change: JournalChangeData,
        snapshot: StateSnapshot,
        previousEntry: StateEntry?,
        journalHandle: StateJournalRecordHandle,
    ): Boolean {
        while (true) {
            val current = waitingCount.get()
            if (current >= maxWaitingEvents) {
                return false
            }
            if (waitingCount.compareAndSet(current, current + 1)) {
                break
            }
        }
        queue.add(ReplayTicket.Change(change, snapshot, previousEntry, journalHandle))
        journalHandle.onSettled(::scheduleDrain)
        return true
    }

    internal fun waitingEventCount(): Int = waitingCount.get()

    private fun scheduleDrain() {
        if (draining.compareAndSet(false, true)) {
            val submitted = try {
                !worker.submit(drainRunnable).isCancelled
            } catch (_: Throwable) {
                false
            }
            if (!submitted) {
                draining.set(false)
            }
        }
    }

    private fun drain() {
        try {
            var keepGoing = true
            while (keepGoing) {
                keepGoing = processHeadTicket()
            }
        } finally {
            draining.set(false)
            val next = queue.peek()
            if (next != null && next.journalHandle.settlement != StateJournalRecordSettlement.PENDING) {
                scheduleDrain()
            }
        }
    }

    private fun processHeadTicket(): Boolean {
        val head = queue.peek() ?: return false
        return when (head.journalHandle.settlement) {
            StateJournalRecordSettlement.PENDING -> false
            StateJournalRecordSettlement.DROPPED -> {
                queue.poll()
                waitingCount.decrementAndGet()
                true
            }
            StateJournalRecordSettlement.WRITTEN -> {
                queue.poll()
                waitingCount.decrementAndGet()
                emitTicket(head)
                true
            }
        }
    }

    private fun emitTicket(ticket: ReplayTicket) {
        try {
            when (ticket) {
                is ReplayTicket.Snapshot -> emitSnapshot(ticket)
                is ReplayTicket.Change -> emitChange(ticket)
            }
        } catch (exc: Throwable) {
            errorHandler.trackSdkError(SdkErrorType.StateReplayEmitFail, exc)
            telemetryService.trackAppliedLimit(StateV2Constants.LIMIT_CHANGE_EVENT, AppliedLimitType.DROP)
        }
    }

    private fun emitSnapshot(ticket: ReplayTicket.Snapshot) {
        val observedNanos = clock.now().millisToNanos()
        val ctx = rootContext().set(
            OtelContextKeys.SDK_LOG_META,
            SdkLogMeta(
                kind = SdkLogKind.STATE_REPLAY,
                callerSuppliedTimestamp = false,
                observedTimeNanos = observedNanos,
            ),
        )
        val processId = processIdentifierProvider()
        val snapshot = ticket.snapshot
        loggerProvider().emit(
            body = null,
            eventName = StateV2Constants.EVENT_NAME_SNAPSHOT,
            timestamp = ticket.partStartTimeMs.millisToNanos(),
            observedTimestamp = observedNanos,
            context = ctx,
            severityNumber = SeverityNumber.INFO,
            severityText = SEVERITY_TEXT_INFO,
        ) {
            setStringAttribute(EmbType.State.key, EmbType.State.value)
            setStringAttribute(StateV2Constants.ATTR_ENTITY_TYPE, StateV2Constants.ENTITY_TYPE_PROCESS)
            setStringAttribute(StateV2Constants.ATTR_ENTITY_ID, processId)
            setLongAttribute(StateV2Constants.ATTR_SEQ, snapshot.seq)
            val entries = snapshot.entries
            for (i in entries.indices) {
                val entry = entries[i]
                if (entry.isSystem) {
                    setStringAttribute(entry.valueTypeKey, StateV2Constants.VALUE_TYPE_SYSTEM)
                }
                setStringAttribute(entry.valueKey, entry.value)
            }
        }
    }

    private fun emitChange(ticket: ReplayTicket.Change) {
        val observedNanos = clock.now().millisToNanos()
        val ctx = rootContext().set(
            OtelContextKeys.SDK_LOG_META,
            SdkLogMeta(
                kind = SdkLogKind.STATE_REPLAY,
                callerSuppliedTimestamp = false,
                observedTimeNanos = observedNanos,
            ),
        )
        val processId = processIdentifierProvider()
        val change = ticket.change
        val previous = ticket.previousEntry
        val verbose = renderingProvider() == StateRendering.VERBOSE

        loggerProvider().emit(
            body = null,
            eventName = StateV2Constants.EVENT_NAME_CHANGE,
            timestamp = change.timestampMs.millisToNanos(),
            observedTimestamp = observedNanos,
            context = ctx,
            severityNumber = SeverityNumber.INFO,
            severityText = SEVERITY_TEXT_INFO,
        ) {
            // Write change's own attributes first, skipping keys owned by the SDK on replay events
            // so the SDK's values always stand while the change log span retains the state's values.
            for ((key, value) in change.attributes) {
                if (key !in SDK_EVENT_RESERVED_KEYS) {
                    setStringAttribute(key, value)
                }
            }

            setStringAttribute(EmbType.State.key, EmbType.State.value)
            setStringAttribute(StateV2Constants.ATTR_ENTITY_TYPE, StateV2Constants.ENTITY_TYPE_PROCESS)
            setStringAttribute(StateV2Constants.ATTR_ENTITY_ID, processId)
            setLongAttribute(StateV2Constants.ATTR_SEQ, change.seq)
            setStringAttribute(StateV2Constants.ATTR_NAME, change.stateName)
            setStringAttribute(StateV2Constants.ATTR_NEW_VALUE, change.newValue)
            if (change.isSystem) {
                setStringAttribute(StateV2Constants.ATTR_NEW_VALUE_TYPE, StateV2Constants.VALUE_TYPE_SYSTEM)
            }
            if (previous != null) {
                setStringAttribute(StateV2Constants.ATTR_PREVIOUS_VALUE, previous.value)
                if (previous.isSystem) {
                    setStringAttribute(StateV2Constants.ATTR_PREVIOUS_VALUE_TYPE, StateV2Constants.VALUE_TYPE_SYSTEM)
                }
            }
            if (verbose) {
                val entries = ticket.snapshot.entries
                for (i in entries.indices) {
                    val entry = entries[i]
                    if (entry.isSystem) {
                        setStringAttribute(entry.valueTypeKey, StateV2Constants.VALUE_TYPE_SYSTEM)
                    }
                    setStringAttribute(entry.valueKey, entry.value)
                }
            }
        }
    }

    private sealed class ReplayTicket(val journalHandle: StateJournalRecordHandle) {
        class Snapshot(
            val partStartTimeMs: Long,
            val snapshot: StateSnapshot,
            journalHandle: StateJournalRecordHandle,
        ) : ReplayTicket(journalHandle)

        class Change(
            val change: JournalChangeData,
            val snapshot: StateSnapshot,
            val previousEntry: StateEntry?,
            journalHandle: StateJournalRecordHandle,
        ) : ReplayTicket(journalHandle)
    }

    private companion object {
        private const val SEVERITY_TEXT_INFO: String = "INFO"
        private val SDK_EVENT_RESERVED_KEYS: Set<String> = setOf(
            EmbType.State.key,
            StateV2Constants.ATTR_ENTITY_TYPE,
            StateV2Constants.ATTR_ENTITY_ID,
            LogAttributes.LOG_RECORD_UID,
        )
    }
}
