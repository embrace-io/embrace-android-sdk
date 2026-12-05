package io.embrace.android.embracesdk.internal.session.persistence.state

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * A journal file that fails on demand, over a real file so that what a failure leaves on disk can be read back.
 */
internal class FakeStateJournalFile(file: File) : StateJournalFile {

    private val access = RandomAccessFile(file, "rw")

    /**
     * How many bytes of the next append reach the file before the append fails, or null for an append that works.
     */
    var failNextAppendAfter: Int? = null
    var failAppends = false
    var failCuts = false

    override var size: Long = access.length()
        private set

    override fun append(bytes: ByteArray) {
        if (failAppends) {
            throw IOException("append")
        }
        access.seek(access.length())
        val partial = failNextAppendAfter
        if (partial != null) {
            failNextAppendAfter = null
            access.write(bytes, 0, partial)
            throw IOException("append")
        }
        access.write(bytes)
        size += bytes.size
    }

    override fun cutBackTo(size: Long) {
        if (failCuts) {
            throw IOException("cut")
        }
        access.setLength(size)
        this.size = size
    }

    override fun close() = access.close()
}
