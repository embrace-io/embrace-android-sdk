package io.embrace.android.embracesdk.internal.utils

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

internal class BoundedInputStreamTest {

    @Test
    fun `a stream within the cap is read whole`() {
        val bytes = ByteArray(10) { it.toByte() }
        assertArrayEquals(bytes, bounded(bytes, 10).readBytes())
    }

    @Test
    fun `a stream under the cap is read whole`() {
        val bytes = ByteArray(5) { it.toByte() }
        assertArrayEquals(bytes, bounded(bytes, 10).readBytes())
    }

    @Test
    fun `a stream over the cap throws rather than truncating`() {
        val exc = assertThrows(BoundedInputStream.LimitExceededException::class.java) {
            bounded(ByteArray(11), 10).readBytes()
        }
        assertEquals(MSG, exc.message)
    }

    @Test
    fun `single byte reads throw past the cap`() {
        val stream = bounded(byteArrayOf(1, 2, 3), 2)
        assertEquals(1, stream.read())
        assertEquals(2, stream.read())
        assertThrows(IOException::class.java) { stream.read() }
    }

    @Test
    fun `single byte reads end at the cap when the delegate ends there`() {
        val stream = bounded(byteArrayOf(1, 2), 2)
        assertEquals(1, stream.read())
        assertEquals(2, stream.read())
        assertEquals(-1, stream.read())
    }

    @Test
    fun `array reads are clamped to the bytes remaining`() {
        val stream = bounded(ByteArray(8) { it.toByte() }, 3)
        val buffer = ByteArray(8)
        assertEquals(3, stream.read(buffer, 0, 8))
        assertThrows(IOException::class.java) { stream.read(buffer, 0, 8) }
    }

    @Test
    fun `skipped bytes count towards the cap`() {
        val stream = bounded(ByteArray(8), 4)
        assertEquals(4L, stream.skip(100))
        assertThrows(IOException::class.java) { stream.read() }
    }

    @Test
    fun `reads keep throwing once the cap is exceeded`() {
        val stream = bounded(byteArrayOf(1, 2, 3), 2)
        stream.read()
        stream.read()
        assertThrows(IOException::class.java) { stream.read() }
        assertThrows(IOException::class.java) { stream.read() }
        assertThrows(IOException::class.java) { stream.read(ByteArray(4), 0, 4) }
    }

    @Test
    fun `a zero cap accepts an empty stream and rejects any byte`() {
        assertEquals(-1, bounded(ByteArray(0), 0).read())
        assertThrows(IOException::class.java) { bounded(byteArrayOf(1), 0).read() }
    }

    @Test
    fun `a negative cap is treated as a zero cap`() {
        assertEquals(-1, bounded(ByteArray(0), -1).read())
        assertThrows(IOException::class.java) { bounded(byteArrayOf(1), -1).read() }
    }

    @Test
    fun `a negative skip does not move the count`() {
        val stream = bounded(ByteArray(4), 2)
        assertEquals(0L, stream.skip(-10))
        assertEquals(2L, stream.skip(10))
        assertThrows(IOException::class.java) { stream.read() }
    }

    @Test
    fun `close is delegated`() {
        var closed = false
        val delegate = object : ByteArrayInputStream(ByteArray(0)) {
            override fun close() {
                closed = true
            }
        }
        BoundedInputStream(delegate, 1, MSG).close()
        assertTrue(closed)
    }

    @Test
    fun `a zero length read at the cap returns 0 whether or not the delegate holds more`() {
        val buffer = ByteArray(10)
        val exact = bounded(ByteArray(10), 10)
        assertEquals(10, exact.read(buffer))
        assertEquals(0, exact.read(buffer, 0, 0))
        assertEquals(-1, exact.read())

        val over = bounded(ByteArray(11), 10)
        assertEquals(10, over.read(buffer))
        assertEquals(0, over.read(buffer, 0, 0))
        assertThrows(IOException::class.java) { over.read(buffer) }
    }

    @Test
    fun `a delegate that returns zero or one byte per read is counted byte by byte`() {
        val stream = BoundedInputStream(TricklingStream(byteArrayOf(10, 20, 30, 40)), 3, MSG)
        val out = ByteArray(4)
        repeat(3) { index ->
            assertEquals(0, stream.read(out, index, 4 - index))
            assertEquals(1, stream.read(out, index, 4 - index))
        }
        assertArrayEquals(byteArrayOf(10, 20, 30, 0), out)
        assertThrows(IOException::class.java) { stream.read(out, 3, 1) }

        assertEquals(3, BoundedInputStream(TricklingStream(ByteArray(3)), 3, MSG).readBytes().size)
    }

    @Test
    fun `a skip that crosses the cap stops at the cap and the next read throws`() {
        val stream = bounded(ByteArray(20), 10)
        assertEquals(10L, stream.skip(15))
        assertEquals(0L, stream.skip(5))
        assertThrows(IOException::class.java) { stream.read() }
    }

    @Test
    fun `mark is not supported and reset throws`() {
        val stream = bounded(ByteArray(20), 10)
        assertFalse(stream.markSupported())
        stream.mark(5)
        assertThrows(IOException::class.java) { stream.reset() }
    }

    @Test
    fun `available never reports more than the cap leaves`() {
        val stream = bounded(ByteArray(100), 5)
        assertEquals(5, stream.available())
        stream.read()
        assertEquals(4, stream.available())
        stream.skip(4)
        assertEquals(0, stream.available())
    }

    @Test
    fun `a delegate failure is not reported as an oversized stream`() {
        val midRead = FailingStream(failAt = 3)
        val stream = BoundedInputStream(midRead, 10, MSG)
        repeat(3) { stream.read() }
        assertSame(midRead.readFailure, assertThrows(IOException::class.java) { stream.read() })
        assertSame(midRead.closeFailure, assertThrows(IOException::class.java) { stream.close() })

        val atCap = FailingStream(failAt = 2)
        val probed = BoundedInputStream(atCap, 2, MSG)
        repeat(2) { probed.read() }
        assertSame(atCap.readFailure, assertThrows(IOException::class.java) { probed.read() })
    }

    /** Returns 0 on every other array read and 1 byte otherwise. */
    private class TricklingStream(private val data: ByteArray) : InputStream() {
        private var pos = 0
        private var zeroNext = true

        override fun read(): Int = if (pos < data.size) data[pos++].toInt() and 0xFF else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) {
                return -1
            }
            zeroNext = !zeroNext
            if (!zeroNext) {
                return 0
            }
            b[off] = data[pos++]
            return 1
        }
    }

    private class FailingStream(private val failAt: Int) : InputStream() {
        val readFailure = IOException("read failed")
        val closeFailure = IOException("close failed")
        private var pos = 0

        override fun read(): Int {
            if (pos++ == failAt) {
                throw readFailure
            }
            return 1
        }

        override fun close() = throw closeFailure
    }

    private fun bounded(bytes: ByteArray, maxBytes: Long) = BoundedInputStream(ByteArrayInputStream(bytes), maxBytes, MSG)

    private companion object {
        const val MSG = "too big"
    }
}
