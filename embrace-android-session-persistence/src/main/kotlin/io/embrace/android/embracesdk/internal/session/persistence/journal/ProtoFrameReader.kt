package io.embrace.android.embracesdk.internal.session.persistence.journal

import okio.BufferedSource
import okio.ByteString
import java.io.EOFException
import java.io.IOException

/**
 * Incremental protobuf frame reader that distinguishes clean end of stream, truncation mid-frame, malformed encoding and I/O errors.
 *
 * The span files' reader collapses those cases, which the journal's rules keep apart, so the journal reads its frames here.
 */
internal class ProtoFrameReader(private val source: BufferedSource) {

    /** The bytes consumed so far. */
    var position: Long = 0
        private set

    /**
     * Reads the key that starts the next frame, or [Read.End] where the stream ends before it.
     */
    fun readKey(): Read {
        val start = position
        return when (val varint = readVarint()) {
            is Read.Number -> keyOf(varint.value)
            Read.Truncated -> if (position == start) Read.End else Read.Truncated
            else -> varint
        }
    }

    /**
     * Reads a varint inside a frame. The stream ending first is a frame cut short.
     */
    fun readVarint(): Read {
        var result = 0L
        for (index in 0 until MAX_VARINT_BYTES) {
            val byte = try {
                if (source.exhausted()) {
                    return Read.Truncated
                }
                source.readByte().toLong() and 0xFF
            } catch (exc: EOFException) {
                return Read.Truncated
            } catch (exc: IOException) {
                return Read.Failed(exc)
            }
            position++
            if (index == MAX_VARINT_BYTES - 1 && byte > 1) {
                return Read.Unfindable
            }
            result = result or ((byte and 0x7F) shl (7 * index))
            if (byte and 0x80 == 0L) {
                return Read.Number(result)
            }
        }
        return Read.Unfindable
    }

    /**
     * Reads the [length] bytes of a frame's body.
     */
    fun readBytes(length: Long): Read = try {
        Read.Bytes(source.readByteString(length)).also { position += length }
    } catch (exc: EOFException) {
        Read.Truncated
    } catch (exc: IOException) {
        Read.Failed(exc)
    }

    /**
     * Passes over the [length] bytes of a frame's body.
     */
    fun skip(length: Long): Read = try {
        source.skip(length)
        position += length
        Read.Skipped
    } catch (exc: EOFException) {
        Read.Truncated
    } catch (exc: IOException) {
        Read.Failed(exc)
    }

    private fun keyOf(key: Long): Read {
        val fieldNumber = key ushr 3
        val wireType = (key and WIRE_TYPE_MASK).toInt()
        val allowed = key >= 0 && fieldNumber in 1..MAX_FIELD_NUMBER
        return if (allowed && wireType in FOLLOWABLE_WIRE_TYPES) {
            Read.Key(fieldNumber.toInt(), wireType)
        } else {
            Read.Unfindable
        }
    }

    /**
     * What one read gave.
     */
    sealed class Read {

        /** The stream ended at a frame boundary. */
        object End : Read()

        /** The stream ended inside a frame. */
        object Truncated : Read()

        /** Malformed length prefix or tag: the next frame boundary is unknown. */
        object Unfindable : Read()

        /** The read failed with an error. */
        class Failed(val cause: IOException) : Read()

        /** A frame's key. */
        class Key(val fieldNumber: Int, val wireType: Int) : Read()

        /** A varint. */
        class Number(val value: Long) : Read()

        /** A frame's body. */
        class Bytes(val value: ByteString) : Read()

        /** A frame's body was passed over. */
        object Skipped : Read()
    }

    companion object {
        const val WIRE_TYPE_VARINT: Int = 0
        const val WIRE_TYPE_FIXED64: Int = 1
        const val WIRE_TYPE_LENGTH_DELIMITED: Int = 2
        const val WIRE_TYPE_FIXED32: Int = 5

        private const val MAX_VARINT_BYTES = 10
        private const val WIRE_TYPE_MASK = 0x7L
        private const val MAX_FIELD_NUMBER = (1L shl 29) - 1

        // a group's end can only be found by parsing what it holds, and the other wire types do not exist
        private val FOLLOWABLE_WIRE_TYPES =
            setOf(WIRE_TYPE_VARINT, WIRE_TYPE_FIXED64, WIRE_TYPE_LENGTH_DELIMITED, WIRE_TYPE_FIXED32)
    }
}
