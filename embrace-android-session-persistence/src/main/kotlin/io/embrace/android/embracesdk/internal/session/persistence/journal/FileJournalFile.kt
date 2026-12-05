package io.embrace.android.embracesdk.internal.session.persistence.journal

import java.io.File
import java.io.FileOutputStream

/**
 * A [JournalFile] on disk. Appends are unbuffered so a completed append is already in the OS's hands if the process is killed.
 */
internal class FileJournalFile(file: File) : JournalFile {

    private val stream = FileOutputStream(file, true)

    override var size: Long = file.length()
        private set

    override fun append(bytes: ByteArray) {
        stream.write(bytes)
        size += bytes.size
    }

    override fun truncate(size: Long) {
        stream.channel.truncate(size)
        this.size = size
    }

    override fun close() {
        stream.close()
    }
}
