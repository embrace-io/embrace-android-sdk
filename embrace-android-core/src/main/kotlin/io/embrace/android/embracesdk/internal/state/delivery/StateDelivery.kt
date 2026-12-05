package io.embrace.android.embracesdk.internal.state.delivery

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.session.persistence.journal.STATE_JOURNAL_FILE_NAME
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalReader
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.changelog.ChangeLogBuilder
import io.embrace.android.embracesdk.internal.state.countState
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Turns a persisted session part's state journal into its `emb-states` span while that part is loaded for sending. Scoped to one
 * launch so an unreadable journal is counted once even if its part is loaded again.
 */
class StateDelivery(
    private val journalReader: StateJournalReader,
    private val changeLogBuilder: ChangeLogBuilder,
    private val telemetryService: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
) {

    private val countedUnread: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val trackedBuildFailures: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    /**
     * Reads the journal in the part folder [partDir].
     */
    fun read(partDir: File): PartJournal = PartJournal(journalReader.read(File(partDir, STATE_JOURNAL_FILE_NAME)))

    /**
     * Counts [partJournal], of the part named [partKey], once in this launch where it cannot be used or a read of it failed after its
     * first record.
     */
    fun countIfUnread(partJournal: PartJournal, partKey: String) {
        if (partJournal.unusable || partJournal.journal?.failedPartWay == true) {
            countUnread(partKey)
        }
    }

    /**
     * Counts [partKey]'s journal as unreadable, at most once per launch.
     */
    fun countUnread(partKey: String) {
        if (countedUnread.add(partKey)) {
            telemetryService.countState(StateCount.JOURNAL_UNREAD)
        }
    }

    /**
     * Adds the `emb-states` span to [envelope] if the journal decodes and the part span has both an id and a start time.
     * If building fails, the envelope is returned unchanged, the failure is reported once per launch and the journal counts as unread.
     */
    fun withChangeLog(
        envelope: Envelope<SessionPartPayload>,
        partJournal: PartJournal,
        partKey: String,
    ): Envelope<SessionPartPayload> {
        val journal = partJournal.journal ?: return envelope
        val partSpan = envelope.getSessionPartSpan() ?: return envelope
        val changeLog = try {
            changeLogBuilder.build(journal, partSpan)
        } catch (exc: Exception) {
            if (trackedBuildFailures.add(partKey)) {
                errorHandler.trackSdkError(SdkErrorType.StateChangeLogBuildFail, exc)
            }
            countUnread(partKey)
            null
        } ?: return envelope
        return envelope.copy(data = envelope.data.copy(spans = envelope.data.spans.orEmpty() + changeLog))
    }
}
