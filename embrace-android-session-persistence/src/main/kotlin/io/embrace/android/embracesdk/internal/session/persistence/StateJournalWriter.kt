package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.state.StateV2Constants
import io.embrace.android.embracesdk.internal.state.journal.JournalChangeData
import io.embrace.android.embracesdk.internal.state.journal.JournalCloseData
import io.embrace.android.embracesdk.internal.state.journal.JournalLimitData
import io.embrace.android.embracesdk.internal.state.journal.JournalOpenData
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecordHandle
import io.embrace.android.embracesdk.internal.state.journal.StateJournalSink
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Append-only writer for one session part's `state_journal.pb` file.
 *
 * Records enter a lock-free queue in sequence order and are drained by a single background worker.
 * Any failure to hand work to the worker, encode a record, stay within file or record size limits,
 * or append to disk stops the journal permanently for this session part.
 */
class StateJournalWriter internal constructor(
    private val target: SessionPartWriteTarget,
    private val worker: BackgroundWorker,
    private val errorHandler: ErrorHandler,
    private val telemetryService: InternalTelemetryService,
    private val maxFileBytes: Long = MAX_PART_FILE_BYTES,
    private val maxRecordBytes: Long = MAX_RECORD_BYTES,
    private val channelFactory: (File) -> JournalFileChannel = { file ->
        RealJournalFileChannel(file, target.counters)
    },
    private val recordEncoder: (StateJournalRecord) -> ByteArray = StateJournalRecord.ADAPTER::encode,
) : StateJournalSink {

    constructor(
        target: SessionPartWriteTarget,
        worker: BackgroundWorker,
        errorHandler: ErrorHandler,
        telemetryService: InternalTelemetryService,
    ) : this(
        target = target,
        worker = worker,
        errorHandler = errorHandler,
        telemetryService = telemetryService,
        maxFileBytes = MAX_PART_FILE_BYTES,
        maxRecordBytes = MAX_RECORD_BYTES,
    )

    private val queue = ConcurrentLinkedQueue<PendingEntry>()
    private val draining = AtomicBoolean(false)
    private val stopCounted = AtomicBoolean(false)
    private val drainRunnable = Runnable(::drainQueue)

    // Refuses new records once true; already-queued records continue draining unless discardQueued is also true.
    @Volatile
    private var stopped: Boolean = false

    // Set only after a worker write failure or hand-over failure so the worker drops remaining queued records.
    @Volatile
    private var discardQueued: Boolean = false

    @Volatile
    var closeAttempted: Boolean = false
        private set

    // Accessed only on the single journal worker thread.
    private var channel: JournalFileChannel? = null
    private var opened: Boolean = false
    private var closedRecordWritten: Boolean = false
    private var lastGoodOffset: Long = 0L

    override val isStopped: Boolean
        get() = stopped

    override fun enqueueOpen(data: JournalOpenData): StateJournalRecordHandle? =
        enqueue(PendingEntry.Open(data, StateJournalRecordHandle()))

    override fun enqueueChange(data: JournalChangeData): StateJournalRecordHandle? =
        enqueue(PendingEntry.Change(data, StateJournalRecordHandle()))

    override fun enqueueLimit(data: JournalLimitData): StateJournalRecordHandle? =
        enqueue(PendingEntry.Limit(data, StateJournalRecordHandle()))

    override fun enqueueClose(data: JournalCloseData): StateJournalRecordHandle? {
        closeAttempted = true
        return enqueue(PendingEntry.Close(data, StateJournalRecordHandle()))
    }

    /**
     * Refuses further records without writing a stop record; any record already queued still drains.
     */
    fun stopAcceptingRecords() {
        stopped = true
    }

    override fun closeFile() {
        drainPendingOnWorker()
        closeChannelOnly()
    }

    private fun closeChannelOnly() {
        runCatching { channel?.close() }
        channel = null
    }

    /**
     * Marks this journal stopped and returns true at most once so callers that detected a hand-over
     * failure under the recorder lock can report the stop count after releasing the lock.
     */
    fun claimStopCount(): Boolean = stopCounted.compareAndSet(false, true)

    private fun enqueue(entry: PendingEntry): StateJournalRecordHandle? {
        if (stopped) {
            entry.handle.markDropped()
            return null
        }
        queue.add(entry)
        if (!scheduleDrain()) {
            stopped = true
            // Only the caller that failed to schedule while no drain was running drops queued items.
            // If another drain is already running, it may still append this entry and settle it.
            return null
        }
        return entry.handle
    }

    private fun scheduleDrain(): Boolean {
        if (!draining.compareAndSet(false, true)) {
            return true
        }
        val submitted = try {
            val future = worker.submit(drainRunnable)
            !future.isCancelled
        } catch (_: Throwable) {
            false
        }
        if (!submitted) {
            stopped = true
            discardQueued = true
            dropAllPending()
            draining.set(false)
            return false
        }
        return true
    }

    private fun drainQueue() {
        while (true) {
            try {
                drainPendingOnWorker()
            } finally {
                draining.set(false)
            }
            if (queue.peek() == null) {
                return
            }
            if (!draining.compareAndSet(false, true)) {
                return
            }
        }
    }

    private fun drainPendingOnWorker() {
        var entry = queue.poll()
        while (entry != null) {
            if (discardQueued || closedRecordWritten) {
                entry.handle.markDropped()
            } else {
                processEntry(entry)
            }
            entry = queue.poll()
        }
    }

    private fun dropAllPending() {
        while (true) {
            val next = queue.poll() ?: break
            next.handle.markDropped()
        }
    }

    private fun processEntry(entry: PendingEntry) {
        when (entry) {
            is PendingEntry.Open -> writeOpen(entry)
            is PendingEntry.Change -> writeAfterOpen(entry, toRecord(entry.data), isClose = false)
            is PendingEntry.Limit -> writeAfterOpen(entry, toRecord(entry.data), isClose = false)
            is PendingEntry.Close -> writeAfterOpen(entry, toRecord(entry.data), isClose = true)
        }
    }

    private fun writeOpen(entry: PendingEntry.Open) {
        val frameBytes = try {
            val payload = recordEncoder(toRecord(entry.data))
            ProtoFrameReader.encodeLengthDelimitedFrame(STATE_JOURNAL_RECORD_TAG, payload)
        } catch (exc: Throwable) {
            errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
            stopFromWorker(entry.handle)
            return
        }

        if (frameBytes.size.toLong() > maxRecordBytes ||
            STATE_JOURNAL_VERSION_HEADER.size.toLong() + frameBytes.size.toLong() > maxFileBytes - STATE_JOURNAL_STOP_FRAME_BYTES
        ) {
            stopFromWorker(entry.handle)
            return
        }

        val partDir = resolvePartDirOrStop(entry.handle) ?: return
        val file = File(partDir, STATE_JOURNAL_FILE_NAME)
        val ch = try {
            channelFactory(file).also { channel = it }
        } catch (exc: Throwable) {
            trackWriteFailureUnlessFolderMissing(partDir, exc)
            stopFromWorker(entry.handle)
            return
        }

        val combined = ByteArray(STATE_JOURNAL_VERSION_HEADER.size + frameBytes.size)
        System.arraycopy(STATE_JOURNAL_VERSION_HEADER, 0, combined, 0, STATE_JOURNAL_VERSION_HEADER.size)
        System.arraycopy(frameBytes, 0, combined, STATE_JOURNAL_VERSION_HEADER.size, frameBytes.size)

        try {
            ch.write(combined)
            lastGoodOffset = ch.size
            opened = true
            entry.handle.markWritten()
        } catch (exc: Throwable) {
            trackWriteFailureUnlessFolderMissing(partDir, exc)
            runCatching { ch.truncate(0L) }
            closeChannelOnly()
            stopFromWorker(entry.handle)
        }
    }

    private fun writeAfterOpen(entry: PendingEntry, record: StateJournalRecord, isClose: Boolean) {
        if (!opened) {
            stopFromWorker(entry.handle)
            return
        }
        val frameBytes = try {
            val payload = recordEncoder(record)
            ProtoFrameReader.encodeLengthDelimitedFrame(STATE_JOURNAL_RECORD_TAG, payload)
        } catch (exc: Throwable) {
            errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
            appendStopRecord()
            stopFromWorker(entry.handle)
            return
        }

        if (frameBytes.size.toLong() > maxRecordBytes ||
            lastGoodOffset + frameBytes.size.toLong() > maxFileBytes - STATE_JOURNAL_STOP_FRAME_BYTES
        ) {
            appendStopRecord()
            stopFromWorker(entry.handle)
            return
        }

        val partDir = resolvePartDirOrStop(entry.handle) ?: return
        val ch = channel ?: run {
            stopFromWorker(entry.handle)
            return
        }

        try {
            ch.write(frameBytes)
            lastGoodOffset = ch.size
            if (isClose) {
                closedRecordWritten = true
            }
            entry.handle.markWritten()
        } catch (exc: Throwable) {
            trackWriteFailureUnlessFolderMissing(partDir, exc)
            val truncated = try {
                ch.truncate(lastGoodOffset)
                true
            } catch (_: Throwable) {
                false
            }
            if (truncated) {
                appendStopRecord()
            }
            stopFromWorker(entry.handle)
        }
    }

    private fun appendStopRecord() {
        val ch = channel ?: return
        if (lastGoodOffset + STATE_JOURNAL_STOP_FRAME_BYTES <= maxFileBytes) {
            runCatching {
                ch.write(STATE_JOURNAL_STOP_FRAME)
                lastGoodOffset = ch.size
            }
        }
    }

    private fun resolvePartDirOrStop(handle: StateJournalRecordHandle): File? {
        val dir = target.directory
        if (dir == null) {
            stopFromWorker(handle)
            return null
        }
        // Check folder without claiming target.giveUp so the first of the part's other writers still
        // reports the missing folder error while the journal writer tracks no error of its own.
        val partDir = target.existingPartDir(dir)
        if (partDir == null) {
            stopFromWorker(handle)
            return null
        }
        return partDir
    }

    private fun trackWriteFailureUnlessFolderMissing(partDir: File, exc: Throwable) {
        if (partDir.isDirectory) {
            errorHandler.trackSdkError(SdkErrorType.StateJournalWriteFail, exc)
        }
    }

    private fun stopFromWorker(handle: StateJournalRecordHandle) {
        stopped = true
        discardQueued = true
        handle.markDropped()
        recordStopCount()
    }

    private fun recordStopCount() {
        if (claimStopCount()) {
            telemetryService.trackAppliedLimit(StateV2Constants.LIMIT_JOURNAL_STOPPED, AppliedLimitType.DROP)
        }
    }

    private fun toRecord(data: JournalOpenData): StateJournalRecord = StateJournalRecord(
        opening = StateJournalOpen(
            process_identifier = data.processIdentifier,
            initial_seq = data.initialSeq,
            part_start_time_ms = data.partStartTimeMs,
            initial_values = data.initialValues.map {
                StateValueEntry(name = it.name, state_value = it.value, is_system = it.isSystem)
            },
            not_in_session_counts = data.notInSessionCounts.entries.map { (name, count) ->
                StateCountEntry(name = name, count = count)
            },
        ),
    )

    private fun toRecord(data: JournalChangeData): StateJournalRecord = StateJournalRecord(
        change = StateJournalChange(
            seq = data.seq,
            timestamp_ms = data.timestampMs,
            state_name = data.stateName,
            new_value = data.newValue,
            is_system = data.isSystem,
            attributes = data.attributes.entries.map { (key, value) ->
                StateAttributeEntry(key = key, attr_value = value)
            },
        ),
    )

    private fun toRecord(data: JournalLimitData): StateJournalRecord = StateJournalRecord(
        limit = StateJournalLimit(
            state_name = data.stateName.orEmpty(),
            limit_value = data.limitValue,
            seq = data.seq,
            timestamp_ms = data.timestampMs,
        ),
    )

    private fun toRecord(data: JournalCloseData): StateJournalRecord = StateJournalRecord(
        close = StateJournalClose(
            last_seq = data.lastSeq,
            total_refused = data.totalRefused,
            has_global_limit = data.globalLimit != null,
            global_limit = data.globalLimit ?: 0,
            state_summaries = data.stateSummaries.map { summary ->
                StateFinalEntry(
                    name = summary.name,
                    refused_count = summary.refusedCount,
                    reported_drop_count = summary.reportedDropCount,
                    has_state_limit = summary.stateLimit != null,
                    state_limit = summary.stateLimit ?: 0,
                    has_final_value = summary.finalValue != null,
                    final_value = summary.finalValue.orEmpty(),
                    final_is_system = summary.finalIsSystem,
                    final_seq = summary.finalSeq ?: 0L,
                )
            },
        ),
    )

    private sealed class PendingEntry(val handle: StateJournalRecordHandle) {
        class Open(val data: JournalOpenData, handle: StateJournalRecordHandle) : PendingEntry(handle)
        class Change(val data: JournalChangeData, handle: StateJournalRecordHandle) : PendingEntry(handle)
        class Limit(val data: JournalLimitData, handle: StateJournalRecordHandle) : PendingEntry(handle)
        class Close(val data: JournalCloseData, handle: StateJournalRecordHandle) : PendingEntry(handle)
    }
}
