package io.embrace.android.embracesdk.internal.utils

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

internal class RedTeamBoundedInputStreamTest {

    // C14 Case 2: read(b, off, 0) at the cap returns 0 without probing past cap
    @Test
    fun `zero length array read at the cap returns zero`() {
        val stream = BoundedInputStream(ByteArrayInputStream(byteArrayOf(1, 2, 3)), 2, MSG)
        val buf = ByteArray(4)
        assertEquals(2, stream.read(buf, 0, 2))
        assertEquals(0, stream.read(buf, 0, 0))
    }

    // C14 Case 3: delegate returning 0 or fewer bytes than requested
    @Test
    fun `delegate returning zero or short reads still enforces exact cap`() {
        val data = byteArrayOf(10, 20, 30, 40)
        var pos = 0
        var zeroNext = true
        val delegate = object : InputStream() {
            override fun read(): Int = if (pos < data.size) data[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= data.size) return -1
                if (zeroNext) {
                    zeroNext = false
                    return 0
                }
                zeroNext = true
                b[off] = data[pos++]
                return 1
            }
        }
        val stream = BoundedInputStream(delegate, 3, MSG)
        val out = ByteArray(4)
        assertEquals(0, stream.read(out, 0, 4))
        assertEquals(1, stream.read(out, 0, 4))
        assertEquals(0, stream.read(out, 1, 3))
        assertEquals(1, stream.read(out, 1, 3))
        assertEquals(0, stream.read(out, 2, 2))
        assertEquals(1, stream.read(out, 2, 2))
        assertArrayEquals(byteArrayOf(10, 20, 30, 0), out)
        assertThrows(IOException::class.java) { stream.read(out, 3, 1) }
    }

    // C14 Case 6: markSupported, mark, reset
    @Test
    fun `mark and reset are unsupported`() {
        val stream = BoundedInputStream(ByteArrayInputStream(byteArrayOf(1, 2)), 2, MSG)
        assertFalse(stream.markSupported())
        stream.mark(10)
        assertThrows(IOException::class.java) { stream.reset() }
    }

    // C14 Case 7: available() clamped to remaining bytes
    @Test
    fun `available is clamped to remaining bytes`() {
        val stream = BoundedInputStream(ByteArrayInputStream(ByteArray(100)), 5, MSG)
        assertEquals(5, stream.available())
        stream.read()
        assertEquals(4, stream.available())
        stream.skip(4)
        assertEquals(0, stream.available())
    }

    // C14 Case 8: delegate throwing IOException mid-read and on close
    @Test
    fun `delegate IOException on read and close propagates`() {
        val readFailure = IOException("disk read error")
        val closeFailure = IOException("close error")
        var reads = 0
        val delegate = object : InputStream() {
            override fun read(): Int {
                if (reads++ == 0) return 42
                throw readFailure
            }

            override fun close() {
                throw closeFailure
            }
        }
        val stream = BoundedInputStream(delegate, 10, MSG)
        assertEquals(42, stream.read())
        val thrownRead = assertThrows(IOException::class.java) { stream.read() }
        assertEquals(readFailure, thrownRead)
        val thrownClose = assertThrows(IOException::class.java) { stream.close() }
        assertEquals(closeFailure, thrownClose)
    }

    private companion object {
        const val MSG = "exceeded"
    }
}
