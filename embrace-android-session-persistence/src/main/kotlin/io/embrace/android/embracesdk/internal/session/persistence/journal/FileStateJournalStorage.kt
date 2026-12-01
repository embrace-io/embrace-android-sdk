package io.embrace.android.embracesdk.internal.session.persistence.journal

import java.io.File
import java.io.FileOutputStream

/**
 * File-backed storage opened in append mode. Writes are unbuffered in this process: once [append] returns the bytes are with
 * the OS, and nothing is lost if the process is killed. No fsync is issued.
 */
class FileStateJournalStorage(private val file: File) : StateJournalStorage {

    private var stream: FileOutputStream? = null

    override fun append(bytes: ByteArray) {
        val output = stream ?: FileOutputStream(file, true).also { stream = it }
        output.write(bytes)
    }

    override fun truncate(size: Long) {
        val output = stream ?: FileOutputStream(file, true).also { stream = it }
        output.channel.truncate(size)
    }

    override fun close() {
        stream?.close()
        stream = null
    }
}
