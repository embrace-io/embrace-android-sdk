package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalRead
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService

/**
 * Converts a session part's journal into the state data delivered with the part, when the part is loaded to be sent. No
 * change history is held in memory: the result is derived from the journal alone, so it is the same whether
 * the part ended in this process or in one that died.
 */
class StateJournalDelivery(
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
) {

    /**
     * What the journal holds, or null where the part has no journal or the journal was left unread, which is counted.
     */
    fun contentsOf(read: StateJournalRead?): StateJournalContents? = when (read) {
        is StateJournalRead.Read -> read.contents
        is StateJournalRead.Unread -> {
            telemetryService.trackAppliedLimit(JOURNAL_UNREAD_LIMIT_TYPE, AppliedLimitType.DROP)
            null
        }

        else -> null
    }

    /**
     * Returns [envelope] with the journal's span appended to its spans, or unchanged if there is nothing to add. The span
     * is constructed directly rather than through OpenTelemetry, so app processors never see it and no live-span limits
     * apply.
     */
    fun withChangeLog(
        envelope: Envelope<SessionPartPayload>,
        contents: StateJournalContents?,
    ): Envelope<SessionPartPayload> {
        if (contents == null) {
            return envelope
        }
        val changeLog = errorHandler.guardSdkCode(SdkErrorType.StateJournalReadFail, null) {
            envelope.getSessionPartSpan()?.let { buildStateChangeLog(contents, it) }
        } ?: return envelope
        return envelope.copy(data = envelope.data.copy(spans = envelope.data.spans.orEmpty() + changeLog))
    }

    companion object {

        /**
         * What a journal that was left unread is counted under in the SDK's own telemetry.
         */
        const val JOURNAL_UNREAD_LIMIT_TYPE: String = "state_journal_unread"
    }
}
