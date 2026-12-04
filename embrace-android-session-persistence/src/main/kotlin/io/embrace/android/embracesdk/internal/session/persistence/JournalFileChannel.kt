package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.utils.FileWriteCounters
import java.io.File
import java.io.FileOutputStream

/**
 * Append-only file channel for one session part's state journal, supporting truncation back to the
 * last whole record after a partial write failure.
 */
internal interface JournalFileChannel : AutoCloseable {

    val size: Long

    fun write(bytes: ByteArray)

    fun truncate(newSize: Long)
}

internal class RealJournalFileChannel(
    private val file: File,
    private val counters: FileWriteCounters,
) : JournalFileChannel {

    private var stream: FileOutputStream? = null

    override var size: Long = file.length()
        private set

    override fun write(bytes: ByteArray) {
        val out = stream ?: FileOutputStream(file, true).also { stream = it }
        out.write(bytes)
        size += bytes.size
        if (bytes.isNotEmpty()) {
            counters.recordWrite(bytes.size.toLong())
        }
    }

    override fun truncate(newSize: Long) {
        val out = stream ?: return
        out.channel.truncate(newSize)
        out.channel.position(newSize)
        size = newSize
    }

    override fun close() {
        stream?.close()
        stream = null
    }
}
