package io.embrace.android.embracesdk.internal.session.persistence

import com.squareup.wire.FieldEncoding
import com.squareup.wire.ProtoReader
import okio.BufferedSource
import okio.ByteString
import java.io.EOFException
import java.io.IOException
import java.net.ProtocolException

/**
 * Reads the frames of an append-only file of a session part, whatever its records hold. Frames
 * are pulled one at a time, so each caller can apply its own limits before the next is consumed.
 *
 * Reading stops at the end of the file, at a limit, or at a frame that cannot be followed.
 */
internal class FrameReader(
    private val source: BufferedSource,
    private val maxBytes: Long,
    private val maxRecordBytes: Long,
) {

    private val reader = ProtoReader(source)
    private var remaining = maxBytes

    /** The length the frame just announced declares, or -1 if it could not be peeked. */
    private var declaredLength = -1L

    /** Whether [peekFrame] has already read the header of the frame that [nextTag] announces next. */
    private var headerPeeked = false

    /** How many bytes of a header the look-ahead has passed. */
    private var headerBytes = 0L

    /** The tag in the header that [peekFrame] last read. */
    var peekedTag: Int = 0
        private set

    /** Whether the header that [peekFrame] last read is that of a length-delimited frame, which is what holds a record. */
    var peekedLengthDelimited: Boolean = false
        private set

    /** The bytes that the frame whose header [peekFrame] last read takes in the file, its header included. */
    var peekedFrameBytes: Long = 0L
        private set

    /** Whether reading stopped at a limit rather than at the end of what was written. */
    var stoppedAtLimit: Boolean = false
        private set

    /** The failure that stopped reading, if the frames could no longer be followed. */
    var corruption: IOException? = null
        private set

    init {
        reader.beginMessage()
    }

    /**
     * Reads the header of the next frame ahead of the frame itself, so that a caller can settle what to do with the
     * frame before any of it is consumed. Returns whether a whole header was there: what it says is then in
     * [peekedTag], [peekedLengthDelimited] and [peekedFrameBytes]. Where none was, either the file ends first or, with
     * [corruption] set, the bytes cannot be followed to the end of a frame.
     *
     * The values are held here and not in an object of their own, as this runs once for every frame of a file.
     */
    fun peekFrame(): Boolean = try {
        peekHeader(source.peek())
    } catch (exc: EOFException) {
        false
    } catch (exc: IOException) {
        recordCorruption(exc)
        false
    }

    /**
     * Passes over the frame whose header [peekFrame] last read, straight from the file and a buffer's worth at a time,
     * so that a frame of any size is never held in memory. Returns false if the file ends inside the frame.
     */
    fun passOverPeekedFrame(): Boolean = try {
        // not through the proto reader, which reads a whole length-delimited frame in before it lets it go
        source.skip(peekedFrameBytes)
        headerPeeked = false
        true
    } catch (exc: EOFException) {
        false
    } catch (exc: IOException) {
        recordCorruption(exc)
        false
    }

    /** The tag of the next frame, or null once there is no further frame to read. */
    fun nextTag(): Int? = try {
        if (headerPeeked) {
            headerPeeked = false
        } else {
            declaredLength = peekDeclaredLength()
        }
        reader.nextTag().takeIf { it != -1 }
    } catch (exc: EOFException) {
        null
    } catch (exc: IOException) {
        recordCorruption(exc)
        null
    }

    /** Skips the frame just announced, which is not charged against the size budget. */
    fun skipFrame(): Boolean = try {
        reader.skip()
        true
    } catch (exc: EOFException) {
        false
    } catch (exc: IOException) {
        recordCorruption(exc)
        false
    }

    /** The varint held by the frame just announced. */
    fun readVarint32(): Int? = try {
        reader.readVarint32()
    } catch (exc: EOFException) {
        null
    } catch (exc: IOException) {
        recordCorruption(exc)
        null
    }

    /** The 64-bit varint held by the frame just announced. */
    fun readVarint64(): Long? = try {
        reader.readVarint64()
    } catch (exc: EOFException) {
        null
    } catch (exc: IOException) {
        recordCorruption(exc)
        null
    }

    /**
     * The record held by the frame just announced, or null if it is torn, corrupt, or past a limit.
     */
    fun readRecord(): ByteString? {
        val record = try {
            if (reader.peekFieldEncoding() == FieldEncoding.LENGTH_DELIMITED && declaredLength !in 0..maxRecordBytes) {
                return stopAtLimit()
            }
            reader.readBytes()
        } catch (exc: EOFException) {
            return null
        } catch (exc: IOException) {
            recordCorruption(exc)
            return null
        }
        remaining -= record.size
        return if (remaining < 0) stopAtLimit() else record
    }

    /**
     * Wire caps nextFieldMinLengthInBytes() at the bytes buffered, so the declared length is read
     * from the frame header before ProtoReader consumes it.
     */
    private fun peekDeclaredLength(): Long = try {
        val header = source.peek()
        val key = header.readVarint()
        if (key < 0 || (key and WIRE_TYPE_MASK) != WIRE_TYPE_LENGTH_DELIMITED) -1 else header.readVarint()
    } catch (exc: IOException) {
        // torn or malformed. If the file itself cannot be read, the frame's own read says so.
        -1
    }

    private fun peekHeader(ahead: BufferedSource): Boolean {
        if (ahead.exhausted()) {
            return false
        }
        headerBytes = 0L
        val key = ahead.readVarint()
        val tag = key ushr WIRE_TYPE_BITS
        if (tag !in 1..MAX_TAG) {
            throw ProtocolException("Unexpected tag in frame header")
        }
        val encoding = key and WIRE_TYPE_MASK
        var length = -1L
        val frameBytes = when (encoding) {
            WIRE_TYPE_VARINT -> {
                ahead.readVarint()
                headerBytes
            }
            WIRE_TYPE_FIXED64 -> headerBytes + FIXED64_BYTES
            WIRE_TYPE_LENGTH_DELIMITED -> {
                length = ahead.readVarint()
                // a length with its top bit set is beyond any file
                if (length < 0 || headerBytes + length < 0) Long.MAX_VALUE else headerBytes + length
            }
            WIRE_TYPE_FIXED32 -> headerBytes + FIXED32_BYTES
            else -> throw ProtocolException("Unexpected field encoding in frame header")
        }
        peekedTag = tag.toInt()
        peekedLengthDelimited = encoding == WIRE_TYPE_LENGTH_DELIMITED
        peekedFrameBytes = frameBytes
        declaredLength = length
        headerPeeked = true
        return true
    }

    /**
     * A varint read from a look-ahead source, counted into [headerBytes]. Throws [EOFException] where the file ends
     * inside it, and [ProtocolException] where it is longer than a varint can be.
     */
    private fun BufferedSource.readVarint(): Long {
        var result = 0L
        var shift = 0
        while (shift < Long.SIZE_BITS) {
            val byte = readByte().toLong()
            headerBytes++
            result = result or ((byte and 0x7F) shl shift)
            if (byte and 0x80 == 0L) {
                return result
            }
            shift += 7
        }
        throw ProtocolException("Malformed varint in frame header")
    }

    private fun stopAtLimit(): ByteString? {
        stoppedAtLimit = true
        return null
    }

    private fun recordCorruption(exc: IOException) {
        corruption = corruption ?: exc
    }

    private companion object {
        const val WIRE_TYPE_BITS = 3
        const val WIRE_TYPE_MASK = 0x7L
        const val WIRE_TYPE_VARINT = 0L
        const val WIRE_TYPE_FIXED64 = 1L
        const val WIRE_TYPE_LENGTH_DELIMITED = 2L
        const val WIRE_TYPE_FIXED32 = 5L
        const val FIXED64_BYTES = 8L
        const val FIXED32_BYTES = 4L

        // protobuf's highest field number
        const val MAX_TAG = (1L shl 29) - 1
    }
}
