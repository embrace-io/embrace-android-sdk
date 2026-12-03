package io.embrace.android.embracesdk.internal.session.persistence.state

/**
 * The fixed points of the state journal's file: its name, its version and the field numbers of its frames.
 */
internal object StateJournalFormat {

    const val FILE_NAME: String = "state_journal.pb"

    /** Format version of the journal file, versioned independently of the other session part files. */
    const val VERSION: Int = 1

    const val VERSION_TAG: Int = 1
    const val RECORD_TAG: Int = 2
}
