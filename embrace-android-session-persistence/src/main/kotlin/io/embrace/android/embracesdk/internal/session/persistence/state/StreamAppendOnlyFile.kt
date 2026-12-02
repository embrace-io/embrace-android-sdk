package io.embrace.android.embracesdk.internal.session.persistence.state

import java.io.File
import java.io.FileOutputStream

/**
 * Appends to [file] through a stream kept open across appends. Each append is one unbuffered write, so a write that
 * returned is with the OS and survives the process dying.
 */
internal class StreamAppendOnlyFile(file: File) : AppendOnlyFile {

    private val stream = FileOutputStream(file, true)

    override var size: Long = file.length()
        private set

    override fun append(bytes: ByteArray) {
        try {
            stream.write(bytes)
        } finally {
            // a failed write may have landed some bytes, which a cut back has to see
            size = stream.channel.size()
        }
    }

    override fun truncate(size: Long) {
        stream.channel.truncate(size)
        this.size = stream.channel.size()
    }

    override fun close() {
        stream.close()
    }
}
