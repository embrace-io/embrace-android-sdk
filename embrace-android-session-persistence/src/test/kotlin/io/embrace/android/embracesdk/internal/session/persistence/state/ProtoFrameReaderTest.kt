package io.embrace.android.embracesdk.internal.session.persistence.state

import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

internal class ProtoFrameReaderTest {

    @Test
    fun `frames are read singly until the file ends`() {
        val reader = reader(
            bytes(0x08, 0x01) + // field 1, varint 1
                bytes(0x12, 0x03, 0x0A, 0x0B, 0x0C) + // field 2, three bytes
                bytes(0x1D, 1, 2, 3, 4) + // field 3, fixed32
                bytes(0x21, 1, 2, 3, 4, 5, 6, 7, 8), // field 4, fixed64
        )

        val version = reader.next() as ProtoFrame.Varint
        assertEquals(1, version.fieldNumber)
        assertEquals(1L, version.value)
        val record = reader.next() as ProtoFrame.Record
        assertEquals(2, record.fieldNumber)
        assertEquals(3, record.bytes.size)
        assertEquals(3, (reader.next() as ProtoFrame.Fixed).fieldNumber)
        assertEquals(4, (reader.next() as ProtoFrame.Fixed).fieldNumber)
        assertSame(ProtoFrame.End, reader.next())
    }

    @Test
    fun `a number encoded with redundant bytes is still read`() {
        val frame = reader(bytes(0x88, 0x00, 0x81, 0x80, 0x00)).next() as ProtoFrame.Varint

        assertEquals(1, frame.fieldNumber)
        assertEquals(1L, frame.value)
    }

    @Test
    fun `a file whose end falls within a frame is cut short`() {
        listOf(
            bytes(0x88), // inside the key
            bytes(0x08, 0x81), // inside a varint
            bytes(0x12), // before the length
            bytes(0x12, 0x05, 1, 2), // inside the record
            bytes(0x1D, 1, 2), // inside a fixed32
        ).forEach { cut ->
            assertSame(cut.contentToString(), ProtoFrame.CutShort, reader(cut).next())
        }
    }

    @Test
    fun `bytes that are invalid in the format yield no frame`() {
        val tenBytesOfContinuation = ByteArray(10) { 0x80.toByte() }
        listOf(
            bytes(0x00, 0x01), // field number 0
            bytes(0x02, 0x00), // field number 0 with a length
            bytes(0x80, 0x80, 0x80, 0x80, 0x10, 0x00), // field number 2^29
            tenBytesOfContinuation + bytes(0x01), // a varint of eleven bytes
            ByteArray(9) { 0x80.toByte() } + bytes(0x02), // a tenth byte above 1
            bytes(0x12) + ByteArray(9) { 0x80.toByte() } + bytes(0x01), // a length of 2^63
            bytes(0x0B), // start group
            bytes(0x0C), // end group
            bytes(0x0E), // wire type 6
            bytes(0x0F), // wire type 7
        ).forEach { invalid ->
            assertSame(invalid.contentToString(), ProtoFrame.Malformed, reader(invalid).next())
        }
    }

    @Test
    fun `the highest field number the format allows is read`() {
        val frame = reader(bytes(0xF8, 0xFF, 0xFF, 0xFF, 0x0F, 0x07)).next() as ProtoFrame.Varint

        assertEquals((1 shl 29) - 1, frame.fieldNumber)
    }

    @Test
    fun `a record whose declared length exceeds the limit is skipped and the next frame is read`() {
        val oversized = bytes(0x12, 0x09) + ByteArray(9)
        val reader = reader(oversized + bytes(0x08, 0x07), maxRecordBytes = 10)

        assertTrue(reader.next() is ProtoFrame.Oversized)
        assertEquals(7L, (reader.next() as ProtoFrame.Varint).value)
    }

    @Test
    fun `the limit on a record counts its header`() {
        val fits = bytes(0x12, 0x08) + ByteArray(8)

        assertTrue(reader(fits, maxRecordBytes = 10).next() is ProtoFrame.Record)
        assertTrue(reader(fits, maxRecordBytes = 9).next() is ProtoFrame.Oversized)
    }

    @Test
    fun `eof inside the skipped bytes of an oversized record reports CutShort`() {
        // a stated length that needs more than 32 bits
        val reader =
            reader(bytes(0x12, 0x85, 0x80, 0x80, 0x80, 0x10, 1, 2, 3), maxRecordBytes = 10, maxBytes = Long.MAX_VALUE)

        assertSame(ProtoFrame.CutShort, reader.next())
    }

    @Test
    fun `a frame that would end past the limit on the file is not read`() {
        val reader = reader(bytes(0x08, 0x01, 0x12, 0x04, 1, 2, 3, 4), maxBytes = 7)

        assertTrue(reader.next() is ProtoFrame.Varint)
        assertSame(ProtoFrame.PastLimit, reader.next())
    }

    @Test
    fun `an error from the file is not taken for its end`() {
        val failure = IOException("disk")
        val failing = object : ForwardingSource(Buffer().write(bytes(0x08, 0x01, 0x12, 0x04, 1, 2))) {
            private var served = 0L

            override fun read(sink: Buffer, byteCount: Long): Long {
                if (served >= 4) {
                    throw failure
                }
                val read = super.read(sink, minOf(byteCount, 4 - served))
                served += read
                return read
            }
        }
        val reader = ProtoFrameReader((failing as Source).buffer(), Long.MAX_VALUE, Long.MAX_VALUE)

        assertTrue(reader.next() is ProtoFrame.Varint)
        assertSame(failure, (reader.next() as ProtoFrame.Failed).cause)
    }

    private fun reader(bytes: ByteArray, maxBytes: Long = 1024, maxRecordBytes: Long = 1024) =
        ProtoFrameReader(Buffer().write(bytes), maxBytes, maxRecordBytes)

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
}
