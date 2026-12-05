package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.utils.FileWriteCounters
import java.io.File
import java.io.FileOutputStream

/**
 * A journal file on the device. Each append goes straight to the operating system, with no buffer of the SDK's own
 * that a dying process would lose.
 */
internal class AppendOnlyStateJournalFile(
    file: File,
    private val counters: FileWriteCounters,
) : StateJournalFile {

    private val stream = FileOutputStream(file, true)

    override var size: Long = file.length()
        private set

    override fun append(bytes: ByteArray) {
        stream.write(bytes)
        size += bytes.size
        counters.recordWrite(bytes.size.toLong())
    }

    override fun cutBackTo(size: Long) {
        stream.channel.truncate(size)
        this.size = size
    }

    override fun close() {
        stream.close()
    }
}
