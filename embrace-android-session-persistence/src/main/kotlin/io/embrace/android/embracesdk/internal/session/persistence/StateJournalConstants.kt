package io.embrace.android.embracesdk.internal.session.persistence

internal const val STATE_JOURNAL_FORMAT_VERSION: Int = 1

internal const val STATE_JOURNAL_VERSION_TAG: Int = 1

internal const val STATE_JOURNAL_RECORD_TAG: Int = 2

internal val STATE_JOURNAL_VERSION_HEADER: ByteArray = byteArrayOf(
    ((STATE_JOURNAL_VERSION_TAG shl 3) or 0).toByte(),
    STATE_JOURNAL_FORMAT_VERSION.toByte(),
)

/**
 * Framed stop record: outer tag 2 (length-delimited), length 2, inner tag 5 (StateJournalStop) length 0.
 */
internal val STATE_JOURNAL_STOP_FRAME: ByteArray = byteArrayOf(
    ((STATE_JOURNAL_RECORD_TAG shl 3) or 2).toByte(),
    2,
    ((5 shl 3) or 2).toByte(),
    0,
)

internal const val STATE_JOURNAL_STOP_FRAME_BYTES: Int = 4
