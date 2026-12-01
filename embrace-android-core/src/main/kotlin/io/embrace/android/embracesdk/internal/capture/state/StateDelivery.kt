package io.embrace.android.embracesdk.internal.capture.state

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.state.ForeignStateStamp
import io.embrace.android.embracesdk.internal.otel.state.OtelStateCapture
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadResult
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Adds what a session part's journal holds to the part as it is read for delivery: its change log, and for a part a dead
 * process left, an end number on each span that process left running and a stamp for its native crash's log.
 */
class StateDelivery(
    private val capture: OtelStateCapture,
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
) {

    private val partsRead: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    /**
     * The part [envelope], with what [journal] holds added. [leftRunning] is the span ids of the spans a dead process
     * left running, or null for a part that ended in the process that wrote it.
     */
    fun apply(
        envelope: Envelope<SessionPartPayload>,
        journal: JournalReadResult?,
        leftRunning: Set<String>?,
    ): Delivered {
        val read = when (journal) {
            null, JournalReadResult.Absent -> return Delivered(envelope, null, null)
            is JournalReadResult.Unread -> {
                if (journal.undecodable) {
                    trackUndecodable()
                }
                if (firstReadOf(envelope)) {
                    telemetryService.trackAppliedLimit(StateRecorder.JOURNAL_UNREAD, AppliedLimitType.DROP)
                }
                return Delivered(envelope, null, null)
            }
            is JournalReadResult.Read -> journal.journal
        }
        if (read.undecodable) {
            trackUndecodable()
        }
        val spans = envelope.data.spans.orEmpty()
        val partSpan = spans.firstOrNull(::isPartSpan) ?: return Delivered(envelope, null, null)
        val changeLog = StateChangeLog.build(partSpan, read) ?: return Delivered(envelope, null, null)

        var delivered = spans
        var crashStamp: ForeignStateStamp? = null
        if (leftRunning != null) {
            val highest = read.highestSeq
            delivered = spans.map { span -> if (span.spanId in leftRunning) span.withEndSeq(highest) else span }
            val (snapshot, stale) = StateChangeLog.deadProcessStamp(read)
            if (!snapshot.isEmpty()) {
                crashStamp = ForeignStateStamp(snapshot, stale)
            }
        }
        val partId = partSpan.partId()
        return Delivered(
            envelope.copy(data = envelope.data.copy(spans = delivered + changeLog)),
            crashStamp,
            partId,
        )
    }

    /**
     * Raised on every read of the part, with no deduplication in this class.
     */
    private fun trackUndecodable() {
        errorHandler.trackSdkError(SdkErrorType.StateJournalReadFail, IllegalStateException("A state journal record did not decode"))
    }

    /**
     * Whether this launch is reading the part [envelope] holds for the first time. A part whose intake is retried is read
     * again, and an unusable journal is counted once.
     */
    private fun firstReadOf(envelope: Envelope<SessionPartPayload>): Boolean {
        // the part's own span names it: any other span carries the id of the part it started in
        val partId = envelope.data.spans.orEmpty().firstOrNull(::isPartSpan)?.partId() ?: return true
        return partsRead.add(partId)
    }

    private fun isPartSpan(span: Span): Boolean =
        span.attributes?.any { it.key == EmbType.Ux.Session.key && it.data == EmbType.Ux.Session.value } == true

    private fun Span.partId(): String? = attributes?.firstOrNull {
        it.key == EmbSessionAttributes.EMB_SESSION_PART_ID
    }?.data

    /**
     * Runs [send], during which a native crash log of the part [delivered] describes is stamped from its journal.
     */
    fun sendWithStamp(delivered: Delivered, send: () -> Unit) {
        val stamp = delivered.crashStamp
        val partId = delivered.sessionPartId
        if (stamp == null || partId == null) {
            send()
        } else {
            capture.withDeadProcessStamp(partId, stamp, send)
        }
    }

    /**
     * Spans still open when the process died take the journal's highest sequence number as their end, unless they
     * started at or after it.
     */
    private fun Span.withEndSeq(highest: Long): Span {
        val attrs = attributes.orEmpty()
        val startSeq = attrs.firstOrNull { it.key == AppStateKeys.SEQ }?.data?.toLongOrNull() ?: 0L
        if (highest <= startSeq || attrs.any { it.key == AppStateKeys.END_SEQ }) {
            return this
        }
        return copy(attributes = attrs + Attribute(AppStateKeys.END_SEQ, highest.toString()))
    }

    class Delivered(
        val envelope: Envelope<SessionPartPayload>,
        val crashStamp: ForeignStateStamp?,
        val sessionPartId: String?,
    )
}
