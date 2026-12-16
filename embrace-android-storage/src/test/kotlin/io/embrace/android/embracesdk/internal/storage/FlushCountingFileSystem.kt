package io.embrace.android.embracesdk.internal.storage

import okio.FileHandle
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.Path

/**
 * Counts the flushes made through the file handles it opens, each of which is an fsync on a real file system.
 */
internal class FlushCountingFileSystem(delegate: FileSystem) : ForwardingFileSystem(delegate) {

    var flushes: Int = 0
        private set

    override fun openReadWrite(file: Path, mustCreate: Boolean, mustExist: Boolean): FileHandle =
        CountingFileHandle(super.openReadWrite(file, mustCreate, mustExist))

    private inner class CountingFileHandle(private val delegate: FileHandle) : FileHandle(delegate.readWrite) {

        override fun protectedRead(fileOffset: Long, array: ByteArray, arrayOffset: Int, byteCount: Int): Int =
            delegate.read(fileOffset, array, arrayOffset, byteCount)

        override fun protectedWrite(fileOffset: Long, array: ByteArray, arrayOffset: Int, byteCount: Int) =
            delegate.write(fileOffset, array, arrayOffset, byteCount)

        override fun protectedFlush() {
            flushes++
            delegate.flush()
        }

        override fun protectedResize(size: Long) = delegate.resize(size)

        override fun protectedSize(): Long = delegate.size()

        override fun protectedClose() = delegate.close()
    }
}
