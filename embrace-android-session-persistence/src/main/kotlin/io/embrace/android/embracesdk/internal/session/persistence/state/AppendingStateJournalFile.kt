package io.embrace.android.embracesdk.internal.session.persistence.state

import java.io.File
import java.io.FileOutputStream

/**
 * A [StateJournalFile] kept open across the appends made to it.
 */
internal class AppendingStateJournalFile(file: File) : StateJournalFile {

    // unbuffered, so a write that returned is with the operating system and not waiting in this process
    private val stream = FileOutputStream(file, true)

    override fun append(bytes: ByteArray) {
        stream.write(bytes)
    }

    override fun truncate(size: Long) {
        stream.channel.truncate(size)
    }

    override fun close() {
        stream.close()
    }
}
