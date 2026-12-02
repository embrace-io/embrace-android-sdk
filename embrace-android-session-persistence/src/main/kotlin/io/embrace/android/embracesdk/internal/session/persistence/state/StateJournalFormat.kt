package io.embrace.android.embracesdk.internal.session.persistence.state

/**
 * The framing of a state journal file: a version frame, then one frame for each record.
 */
internal object StateJournalFormat {

    /** Versioned separately from the part folder layout. */
    const val VERSION: Int = 1

    const val VERSION_TAG: Int = 1
    const val RECORD_TAG: Int = 2

    val VERSION_FRAME: ByteArray = StateJournalFrames.ADAPTER.encode(StateJournalFrames(format_version = VERSION))

    val STOP_FRAME: ByteArray = frame(StateJournalRecordProto(stop = StateJournalStopProto()))

    /** The bytes [record] takes once framed. */
    fun frame(record: StateJournalRecordProto): ByteArray =
        StateJournalFrames.ADAPTER.encode(StateJournalFrames(records = listOf(record)))
}
