package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.delivery.rollup.SpanRollup
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.utils.SystemTrace
import java.io.File
import java.io.IOException

/**
 * Appends ended spans to the log a session part directory holds.
 *
 * A write only adds to the log, so its cost is proportional to the spans being written rather than
 * to everything logged for the session part so far. The exception is a rollup, which can replace the
 * log once it has grown large and when the session part ends. Each record is self contained,
 * which lets [readCompletedSpans] recover every span logged before a process died mid-append. Each
 * append ends with the time it was written.
 *
 * The session span of a session part is logged here too, once that part has ended.
 */
class CompletedSpansWriter(
    private val target: SessionPartWriteTarget,
    private val errorHandler: ErrorHandler,
    private val rollup: SpanRollup,
    private val maxBytes: Long = MAX_PART_FILE_BYTES,
    private val maxRecordBytes: Long = MAX_RECORD_BYTES,
    private val maxRecords: Int = MAX_PERSISTED_SPANS,
) {

    @Volatile
    private var reportedDrop = false

    private var file: SpanCollectionFile? = null

    /**
     * Records logged for [countedDirectory]. Closing the file leaves the log, so the count stands.
     */
    private var records = 0
    private var countedDirectory: SessionPartDirectory? = null

    private var rollupGuard = RollupGuard()

    /**
     * Size of the log after the last rollup attempt. Until it grows past this there is nothing new to roll up.
     */
    private var attemptedBytes = 0L

    /**
     * Appends [spans] to the log for the active session part, leaving the spans already logged in
     * place. A session part in which nothing completed has no log at all, which reconstruction
     * reads back as no completed spans.
     */
    fun write(spans: List<Span>): Boolean = SystemTrace.trace("mf-write-completed-spans") {
        try {
            writeImpl(spans)
        } catch (exc: Throwable) {
            closeFile()
            target.reportWriteFailure(exc, ::trackFailure)
            false
        }
    }

    /**
     * Rolls up the log whatever its size. This is for a session part that has ended, once every write for it has run.
     */
    fun rollUp() {
        errorHandler.guardSdkCode(SdkErrorType.CompletedSpansWriteFail) {
            openFile()?.let(::rollUpFile)
        }
    }

    /**
     * Releases the file held open for the session part written to so far.
     */
    fun close() {
        closeFile()
    }

    private fun writeImpl(spans: List<Span>): Boolean {
        if (spans.isEmpty()) {
            return true
        }
        val accepted = spanRecords(spans, Long.MAX_VALUE, maxRecordBytes, ::reportDrop)
        val incoming = accepted.sumOf(::recordSize)
        openFile()?.let { open ->
            if (rollupGuard.allows(open.size + incoming)) {
                rollUpFile(open)
            }
        }
        val file = openFile() ?: return false
        val header = if (file.size == 0L) VERSION_HEADER else ByteArray(0)
        val writtenAt = target.currentTimeMs()
        val budget = maxBytes - file.size - header.size - writtenAtSize(writtenAt)
        val written = (if (incoming <= budget) accepted else accepted.takeWithin(budget)).capped()
        if (written.isEmpty()) {
            return false
        }
        val appended = SpanCollection(spans = written, written_at_ms = writtenAt)
        file.append(header + SpanCollection.ADAPTER.encode(appended))
        records += written.size
        return true
    }

    /**
     * Rolls up [open], unless nothing was added to it since the last attempt.
     */
    private fun rollUpFile(open: SpanCollectionFile) {
        if (open.size <= attemptedBytes) {
            return
        }
        onRollupAttempt(open.size)
        SystemTrace.trace("mf-roll-up-completed-spans") {
            errorHandler.guardSdkCode(SdkErrorType.CompletedSpansWriteFail) {
                val partDir = target.partDir(open.directory, ::trackFailure) ?: return@guardSdkCode
                closeFile()
                rollUpSpanFile(partDir, COMPLETED_SPANS_FILE_NAME, maxBytes, target.counters, rollup) { source ->
                    readCompletedSpans(source, maxBytes, maxRecordBytes, maxRecords)
                }?.let { remaining ->
                    records = remaining
                    onRollupAttempt(File(partDir, COMPLETED_SPANS_FILE_NAME).length())
                }
            }
        }
    }

    private fun onRollupAttempt(sizeBytes: Long) {
        attemptedBytes = sizeBytes
        rollupGuard.onAttempt(sizeBytes)
    }

    /**
     * The records up to the first that would take the log past [budget].
     */
    private fun List<SpanProto>.takeWithin(budget: Long): List<SpanProto> {
        var remaining = budget
        val kept = takeWhile { record ->
            remaining -= recordSize(record)
            remaining >= 0
        }
        if (kept.size < size) {
            reportDrop()
        }
        return kept
    }

    /**
     * The records of this batch the log can still hold. Reconstruction refuses to read past
     * [maxRecords] spans of a session part, so anything beyond it costs the write without ever
     * being delivered. The session span is exempt from [maxRecords].
     */
    private fun List<SpanProto>.capped(): List<SpanProto> {
        var allowed = (maxRecords - records).coerceAtLeast(0)
        if (size <= allowed) {
            return this
        }
        val kept = ArrayList<SpanProto>(allowed + 1)
        var sessionSpanRetained = false
        for (span in this) {
            if (span.isSessionSpan()) {
                sessionSpanRetained = true
                kept.add(span)
            } else if (allowed > 0) {
                kept.add(span)
                allowed--
            } else if (sessionSpanRetained) {
                break
            }
        }
        if (kept.size < size) {
            reportDrop()
        }
        return kept
    }

    /**
     * The file to append to, or null if the active session part has no directory on disk.
     */
    private fun openFile(): SpanCollectionFile? {
        val directory = target.directory ?: return null
        if (directory != countedDirectory) {
            closeFile()
            countedDirectory = directory
            records = 0
            rollupGuard = RollupGuard()
            attemptedBytes = 0L
        }
        file?.let { return it }
        val partDir = target.partDir(directory, ::trackFailure) ?: return null
        return SpanCollectionFile(directory, File(partDir, COMPLETED_SPANS_FILE_NAME), target.counters)
            .also { file = it }
    }

    private fun closeFile() {
        val open = file ?: return
        file = null
        errorHandler.guardSdkCode(SdkErrorType.CompletedSpansWriteFail, open::close)
    }

    private fun reportDrop() {
        if (!reportedDrop) {
            reportedDrop = true
            trackFailure(IOException(DROPPED_COMPLETED_SPAN_MSG))
        }
    }

    private fun trackFailure(exc: Throwable) {
        errorHandler.trackSdkError(SdkErrorType.CompletedSpansWriteFail, exc)
    }
}
