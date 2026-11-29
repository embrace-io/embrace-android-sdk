package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.utils.SystemTrace
import java.io.File
import java.io.IOException

/**
 * Reconstructs the telemetry persisted in a session part directory into an envelope that can be
 * delivered.
 */
class SessionReconstructionService(
    private val sessionsDir: Lazy<File>,
    private val errorHandler: ErrorHandler,
    private val readStateJournal: Boolean = false,
    private val stateCounter: StateCounter = StateCounter.NONE,
) {

    private val decoder = SessionPartDecoder(errorHandler)

    /**
     * Reconstructs the envelope for the given session part, along with when its files were last
     * written, or null if it cannot be read.
     */
    fun reconstruct(directory: SessionPartDirectory): DecodedSessionPart? =
        SystemTrace.trace("mf-session-reconstruct") {
            errorHandler.guardSdkCode(SdkErrorType.SessionReconstructionFail, null) {
                val partDir = File(sessionsDir.value, directory.dirName)
                if (!partDir.isDirectory) {
                    errorHandler.trackSdkError(SdkErrorType.SessionReconstructionFail, IOException(MISSING_PART_DIR_MSG))
                    return@guardSdkCode null
                }
                decoder.decode(FileSessionPartSource(partDir))?.let { decoded ->
                    if (readStateJournal) decoded.withStateJournal(partDir) else decoded
                }
            }
        }

    /**
     * Reads the part's state journal from the part directory. A journal in an unsupported format version is skipped, and an
     * undecodable record is reported. A bad journal never fails the part itself.
     */
    private fun DecodedSessionPart.withStateJournal(partDir: File): DecodedSessionPart {
        val readout = when (val result = StateJournalReader.read(partDir)) {
            StateJournalResult.Absent -> null
            StateJournalResult.UnreadVersion -> {
                stateCounter.count(StateCount.JOURNAL_UNREAD)
                null
            }
            is StateJournalResult.Read -> {
                if (result.decodeFailed) {
                    errorHandler.trackSdkError(SdkErrorType.SessionReconstructionFail, IOException(UNDECODABLE_JOURNAL_MSG))
                }
                result.readout
            }
        }
        return DecodedSessionPart(envelope, lastWrittenMs, readout)
    }

    private companion object {
        const val UNDECODABLE_JOURNAL_MSG = "A record of a state journal does not decode"
    }
}
