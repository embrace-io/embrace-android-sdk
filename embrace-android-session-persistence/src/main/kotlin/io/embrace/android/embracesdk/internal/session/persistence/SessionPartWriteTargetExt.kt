package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.session.persistence.journal.FileStateJournalStorage
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalFormat
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalWriter
import java.io.File

/**
 * Opens the writer for the state journal of the session part this target writes to, or returns null if that part has no
 * directory on disk. A write that fails is reported to [onFailure].
 */
fun SessionPartWriteTarget.openStateJournalWriter(onFailure: (Throwable) -> Unit): StateJournalWriter? {
    val directory = directory ?: return null
    val partDir = partDir(directory, onFailure) ?: return null
    return StateJournalWriter(
        storage = FileStateJournalStorage(File(partDir, StateJournalFormat.FILE_NAME)),
        onBytesWritten = counters::recordWrite,
        onFailure = onFailure,
    )
}
