package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.internal.session.persistence.StateJournalEntry
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalFile
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalStop

/**
 * What every state journal file starts with, and ends with when its writing ended early.
 */
internal object StateJournalFormat {

    const val FILE_NAME = "state_journal.pb"

    /**
     * Value of `format_version` in the first frame of a state journal file.
     */
    const val FORMAT_VERSION: Int = 1

    /** The frame a journal opens with, stamping the layout its entries are written in. */
    val HEADER: ByteArray = StateJournalFile.ADAPTER.encode(StateJournalFile(format_version = FORMAT_VERSION))

    /** The frame that marks a journal whose writing ended early. */
    val STOP_FRAME: ByteArray = StateJournalEntry(stop = StateJournalStop()).toFrame()
}
