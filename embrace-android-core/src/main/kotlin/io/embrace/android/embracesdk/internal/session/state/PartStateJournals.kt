package io.embrace.android.embracesdk.internal.session.state

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.state.StateChangeLogBuilder
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalContents
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalReadResult
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalReader
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Reads the journal of state changes that a stored session part holds, while that part is being loaded for delivery.
 *
 * A part can be read more than once in a launch. An unread journal is counted the first time only, and
 * a failure to build the change log is reported the first time only.
 */
class PartStateJournals(
    private val sessionsDir: Lazy<File>,
    private val reader: StateJournalReader,
    private val changeLogBuilder: StateChangeLogBuilder,
    private val telemetry: InternalTelemetryService,
    private val errorHandler: ErrorHandler,
) {
    private val countedUnread: MutableSet<SessionPartDirectory> = Collections.newSetFromMap(ConcurrentHashMap())
    private val reportedBuildFailure: MutableSet<SessionPartDirectory> = Collections.newSetFromMap(ConcurrentHashMap())

    /**
     * @param sessionPartSpan the part's own span, or null if the part holds none
     */
    fun read(directory: SessionPartDirectory, sessionPartSpan: Span?): PartStateJournal {
        val result = errorHandler.guardSdkCode<StateJournalReadResult>(
            SdkErrorType.StateJournalDecodeFail,
            StateJournalReadResult.Unusable,
        ) {
            reader.read(File(sessionsDir.value, directory.dirName))
        }
        val contents = usableContents(result, directory, sessionPartSpan)
        return PartStateJournal(contents) { span -> contents?.let { buildChangeLog(directory, it, span) } }
    }

    /**
     * What [result] holds that the part can use, counting an unread journal.
     */
    private fun usableContents(
        result: StateJournalReadResult,
        directory: SessionPartDirectory,
        sessionPartSpan: Span?,
    ): StateJournalContents? {
        // a span that cannot carry a change log is the reason the part gets none, whatever its journal is like, so
        // nothing is counted against the journal
        val counts = sessionPartSpan == null || changeLogBuilder.canBuildFor(sessionPartSpan)
        return when (result) {
            StateJournalReadResult.NoJournal -> null

            StateJournalReadResult.Unusable -> {
                if (counts) {
                    countUnread(directory)
                }
                null
            }

            is StateJournalReadResult.Read -> if (sessionPartSpan == null && result.contents.processIdentifier == null) {
                // ownership unknown: neither a session span nor the opening record identifies the writer
                countUnread(directory)
                null
            } else {
                if (result.readFailed && counts) {
                    countUnread(directory)
                }
                result.contents
            }
        }
    }

    private fun buildChangeLog(directory: SessionPartDirectory, contents: StateJournalContents, sessionPartSpan: Span): Span? =
        try {
            changeLogBuilder.build(contents, sessionPartSpan)
        } catch (failure: Throwable) {
            countUnread(directory)
            if (reportedBuildFailure.add(directory)) {
                errorHandler.trackSdkError(SdkErrorType.StateChangeLogBuildFail, failure)
            }
            null
        }

    private fun countUnread(directory: SessionPartDirectory) {
        if (countedUnread.add(directory)) {
            StateCount.JOURNAL_UNREAD.track(telemetry)
        }
    }
}
