package io.embrace.android.embracesdk.internal.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Red-team cases for [BoundedInputStream] that BoundedInputStreamTest does not cover. Belongs beside it.
 *
 * Run: ./gradlew :embrace-android-infra:test --tests "*BoundedInputStreamRedTeamTest"
 */
internal class BoundedInputStreamRedTeamTest {

    /** Returns 0 for the first array read, then one byte per read. */
    private class TricklingStream(private val data: ByteArray) : InputStream() {
        private var pos = 0
        private var first = true
        override fun read(): Int = if (pos < data.size) data[pos++].toInt() and 0xFF else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (first) {
                first = false
                return 0
            }
            if (pos >= data.size) {
                return -1
            }
            b[off] = data[pos++]
            return 1
        }
    }

    private class FailingStream(private val failAt: Int) : InputStream() {
        private var pos = 0
        var closeCalls = 0
        override fun read(): Int {
            if (pos++ == failAt) {
                throw IOException("delegate failed")
            }
            return 1
        }

        override fun close() {
            closeCalls++
            throw IOException("close failed")
        }
    }

    @Test
    fun `C14 case 2 - a zero length read at the cap returns 0 whether or not the delegate holds more`() {
        val exact = BoundedInputStream(ByteArrayInputStream(ByteArray(10)), 10, "over")
        val buf = ByteArray(10)
        assertEquals(10, exact.read(buf))
        assertEquals(0, exact.read(buf, 0, 0))
        assertEquals(-1, exact.read())

        val over = BoundedInputStream(ByteArrayInputStream(ByteArray(11)), 10, "over")
        assertEquals(10, over.read(buf))
        assertEquals(0, over.read(buf, 0, 0))
        assertThrows(IOException::class.java) { over.read(buf) }
    }

    @Test
    fun `C14 case 3 - a delegate that returns zero or one byte per read is counted byte by byte`() {
        assertEquals(5, BoundedInputStream(TricklingStream(ByteArray(5)), 5, "over").readBytes().size)
        assertThrows(IOException::class.java) { BoundedInputStream(TricklingStream(ByteArray(6)), 5, "over").readBytes() }
    }

    @Test
    fun `C14 case 4 - a skip that crosses the cap stops at the cap and the next read throws`() {
        val stream = BoundedInputStream(ByteArrayInputStream(ByteArray(20)), 10, "over")
        assertEquals(10L, stream.skip(15))
        assertEquals(0L, stream.skip(5))
        assertThrows(IOException::class.java) { stream.read() }
    }

    @Test
    fun `C14 case 6 - mark is not supported and reset throws`() {
        val stream = BoundedInputStream(ByteArrayInputStream(ByteArray(20)), 10, "over")
        assertFalse(stream.markSupported())
        stream.mark(5)
        assertThrows(IOException::class.java) { stream.reset() }
    }

    @Test
    fun `C14 case 7 - available never reports more than the cap leaves`() {
        val stream = BoundedInputStream(ByteArrayInputStream(ByteArray(20)), 10, "over")
        assertEquals(10, stream.available())
        stream.read(ByteArray(10))
        assertEquals(0, stream.available())
    }

    @Test
    fun `C14 case 8 - a delegate failure is not reported as an oversized stream`() {
        val delegate = FailingStream(3)
        val stream = BoundedInputStream(delegate, 10, "over")
        val midRead = assertThrows(IOException::class.java) { repeat(5) { stream.read() } }
        assertEquals("delegate failed", midRead.message)

        // the probe read past the cap fails in the delegate: the caller must see that failure, not the cap's message
        val atCap = BoundedInputStream(FailingStream(2), 2, "over")
        atCap.read()
        atCap.read()
        val probe = assertThrows(IOException::class.java) { atCap.read() }
        assertEquals("delegate failed", probe.message)

        val close = assertThrows(IOException::class.java) { stream.close() }
        assertEquals("close failed", close.message)
        assertEquals(1, delegate.closeCalls)
    }
}
