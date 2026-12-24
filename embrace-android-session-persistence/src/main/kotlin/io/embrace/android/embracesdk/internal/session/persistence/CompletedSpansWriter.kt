package io.embrace.android.embracesdk.internal.session.persistence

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
 * The log is only ever added to, so the cost of a write is proportional to the spans being written
 * rather than to everything logged for the session part so far. Each record is self contained,
 * which lets [readCompletedSpans] recover every span logged before a process died mid-append. Each
 * append ends with the time it was written.
 *
 * The session span of a session part is logged here too, once that part has ended.
 */
class CompletedSpansWriter(
    private val target: SessionPartWriteTarget,
    private val errorHandler: ErrorHandler,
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
     * Releases the file held open for the session part written to so far.
     */
    fun close() {
        closeFile()
    }

    private fun writeImpl(spans: List<Span>): Boolean {
        if (spans.isEmpty()) {
            return true
        }
        val file = openFile() ?: return false
        val header = if (file.size == 0L) VERSION_HEADER else ByteArray(0)
        val writtenAt = target.currentTimeMs()
        val budget = maxBytes - file.size - header.size - writtenAtSize(writtenAt)
        val written = spanRecords(spans, budget, maxRecordBytes, ::reportDrop).capped()
        if (written.isEmpty()) {
            return false
        }
        val appended = SpanCollection(spans = written, written_at_ms = writtenAt)
        file.append(header + SpanCollection.ADAPTER.encode(appended))
        records += written.size
        return true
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
        var firstDropped: SpanProto? = null
        for (span in this) {
            if (span.isSessionSpan()) {
                sessionSpanRetained = true
                kept.add(span)
            } else if (allowed > 0) {
                kept.add(span)
                allowed--
            } else {
                firstDropped = firstDropped ?: span
                if (sessionSpanRetained) {
                    break
                }
            }
        }
        firstDropped?.let { reportDrop(it, "$maxRecords spans per session part") }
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

    private fun reportDrop(record: SpanProto, limit: String) {
        if (!reportedDrop) {
            reportedDrop = true
            trackFailure(IOException(droppedSpanMessage(DROPPED_COMPLETED_SPAN_MSG, record, limit)))
        }
    }

    private fun trackFailure(exc: Throwable) {
        errorHandler.trackSdkError(SdkErrorType.CompletedSpansWriteFail, exc)
    }
}
