package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.logging.SdkErrorType

/**
 * A complete frame of a state journal that the read passed over because nothing in it could be used, with the
 * [failure] that says why.
 */
class DroppedStateRecord(
    val kind: Kind,
    val failure: Throwable,
) {

    /**
     * Why a frame was passed over, and the error it is reported as.
     */
    enum class Kind(val errorType: SdkErrorType) {

        /** A record this SDK cannot decode. */
        UNDECODABLE(SdkErrorType.StateJournalRecordUndecodable),

        /** A frame that is not a record. */
        UNKNOWN_FRAME(SdkErrorType.StateJournalFrameUnknown),

        /** A change numbered at or below the change before it. */
        OUT_OF_ORDER(SdkErrorType.StateJournalChangeOutOfOrder),
    }
}
