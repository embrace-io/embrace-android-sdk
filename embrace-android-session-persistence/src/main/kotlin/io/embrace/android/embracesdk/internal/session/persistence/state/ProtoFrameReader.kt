package io.embrace.android.embracesdk.internal.session.persistence.state

import okio.BufferedSource
import java.io.EOFException
import java.io.IOException

/**
 * Reads a file of protobuf fields one frame at a time, telling apart a file that simply ends, one that fails to
 * read, and bytes that are not protobuf at all, so that the caller can decide what each costs.
 *
 * It checks what a general protobuf decoder lets through, such as a field number of zero or a number written in
 * more bytes than the format allows, because a file that was not written by this SDK must not be read as if it was.
 * The reader of a part's span files keeps its own, more lenient parsing, so that how those files are read does not
 * change with this one.
 *
 * @param maxBytes how much of the file is read at most
 * @param maxRecordBytes the largest a length-delimited frame may be, counted with its header
 */
internal class ProtoFrameReader(
    private val source: BufferedSource,
    private val maxBytes: Long,
    private val maxRecordBytes: Long,
) {

    private var position = 0L

    fun next(): ProtoFrame = try {
        readFrame()
    } catch (exc: EOFException) {
        ProtoFrame.CutShort
    } catch (exc: MalformedFrameException) {
        ProtoFrame.Malformed
    } catch (exc: IOException) {
        ProtoFrame.Failed(exc)
    }

    private fun readFrame(): ProtoFrame {
        if (source.exhausted()) {
            return ProtoFrame.End
        }
        val start = position
        val key = readVarint()
        val fieldNumber = key ushr WIRE_TYPE_BITS
        if (fieldNumber < MIN_FIELD_NUMBER || fieldNumber > MAX_FIELD_NUMBER) {
            throw MalformedFrameException()
        }
        return when ((key and WIRE_TYPE_MASK).toInt()) {
            WIRE_TYPE_VARINT -> withinLimit(ProtoFrame.Varint(fieldNumber.toInt(), readVarint()))
            WIRE_TYPE_FIXED64 -> fixed(fieldNumber.toInt(), FIXED64_BYTES)
            WIRE_TYPE_FIXED32 -> fixed(fieldNumber.toInt(), FIXED32_BYTES)
            WIRE_TYPE_LENGTH_DELIMITED -> lengthDelimited(fieldNumber.toInt(), start)
            else -> throw MalformedFrameException()
        }
    }

    private fun lengthDelimited(fieldNumber: Int, start: Long): ProtoFrame {
        val length = readVarint()
        if (length < 0) {
            throw MalformedFrameException()
        }
        val headerBytes = position - start
        // compared this way round so that a huge stated length cannot overflow the sum
        if (length > maxBytes - position) {
            return ProtoFrame.PastLimit
        }
        if (length > maxRecordBytes - headerBytes) {
            skip(length)
            return ProtoFrame.Oversized(fieldNumber)
        }
        val bytes = source.readByteString(length)
        position += length
        return ProtoFrame.Record(fieldNumber, bytes)
    }

    private fun fixed(fieldNumber: Int, width: Long): ProtoFrame {
        skip(width)
        return withinLimit(ProtoFrame.Fixed(fieldNumber))
    }

    private fun withinLimit(frame: ProtoFrame): ProtoFrame = if (position > maxBytes) ProtoFrame.PastLimit else frame

    private fun skip(byteCount: Long) {
        source.skip(byteCount)
        position += byteCount
    }

    /**
     * A number as protobuf writes it, in ten bytes at most, of which the tenth can only hold the last bit.
     */
    private fun readVarint(): Long {
        var result = 0L
        for (index in 0 until MAX_VARINT_BYTES) {
            val byte = source.readByte().toInt()
            position++
            val isLast = byte and CONTINUATION_BIT == 0
            if (index == MAX_VARINT_BYTES - 1 && (!isLast || byte > 1)) {
                throw MalformedFrameException()
            }
            result = result or ((byte and PAYLOAD_BITS).toLong() shl (index * BITS_PER_BYTE))
            if (isLast) {
                return result
            }
        }
        throw MalformedFrameException()
    }

    private class MalformedFrameException : IOException()

    private companion object {
        const val WIRE_TYPE_BITS = 3
        const val WIRE_TYPE_MASK = 0x7L
        const val WIRE_TYPE_VARINT = 0
        const val WIRE_TYPE_FIXED64 = 1
        const val WIRE_TYPE_LENGTH_DELIMITED = 2
        const val WIRE_TYPE_FIXED32 = 5
        const val FIXED64_BYTES = 8L
        const val FIXED32_BYTES = 4L
        const val MIN_FIELD_NUMBER = 1L
        const val MAX_FIELD_NUMBER = (1L shl 29) - 1
        const val MAX_VARINT_BYTES = 10
        const val BITS_PER_BYTE = 7
        const val CONTINUATION_BIT = 0x80
        const val PAYLOAD_BITS = 0x7F
    }
}
