package io.embrace.android.embracesdk.internal.session.persistence

import okio.BufferedSource
import okio.ByteString
import java.io.EOFException
import java.io.IOException

/**
 * Outcome of reading one top-level protobuf wire frame from an append-only session-part file.
 */
internal sealed class ProtoFrame {
    data class Varint(val tag: Int, val value: Long, val frameBytes: Long) : ProtoFrame()
    data class LengthDelimited(val tag: Int, val bytes: ByteString, val frameBytes: Long) : ProtoFrame()
    data class OversizedLengthDelimited(val tag: Int, val frameBytes: Long) : ProtoFrame()
    data class Skipped(val tag: Int, val wireType: Int, val frameBytes: Long) : ProtoFrame()
    object EndOfStream : ProtoFrame()

    /**
     * The stream ended mid-frame. [tornKeyValue] holds the bits accumulated before EOF when a
     * frame's key varint was cut short (matching a whole key iff those bytes start an overlong
     * encoding of that key); [tornVarintTag] holds the field number of a varint frame whose value
     * varint was cut short.
     */
    data class TornTail(
        val tornKeyValue: Long? = null,
        val tornVarintTag: Int? = null,
    ) : ProtoFrame()
    object FileLimitReached : ProtoFrame()
    data class Malformed(val reason: String) : ProtoFrame()
    data class ReadError(val error: IOException) : ProtoFrame()
}

/**
 * Pull-based protobuf frame reader shared by append-only session-part files (span collections and
 * state journals).
 *
 * When [includeFrameInLimits] is true (state journals), both [maxFileBytes] and [maxRecordBytes]
 * count the full frame as written on disk (tag varint, length varint, and payload), and every frame
 * counts toward [maxFileBytes]. When false (span collections), limits apply to record payload bytes
 * alone. When [skipOversizedRecords] is true, an oversized record's bytes are skipped before
 * returning [ProtoFrame.OversizedLengthDelimited] so the caller can continue with subsequent frames.
 */
internal class ProtoFrameReader(
    private val source: BufferedSource,
    private val maxFileBytes: Long,
    private val maxRecordBytes: Long,
    private val includeFrameInLimits: Boolean = true,
    private val skipOversizedRecords: Boolean = true,
) {
    var bytesConsumed: Long = 0L
        private set

    fun nextFrame(recordTag: Int): ProtoFrame {
        if (includeFrameInLimits && bytesConsumed >= maxFileBytes) {
            return ProtoFrame.FileLimitReached
        }
        val eofCheck = checkEndOfStream()
        if (eofCheck != null) {
            return eofCheck
        }

        val key = when (val keyRead = readVarint(firstByteOfFrame = true)) {
            is VarintResult.Value -> keyRead
            else -> return keyRead.toFrame(isFirstByte = true)
        }

        val tagLong = key.value ushr 3
        val wireType = (key.value and WIRE_TYPE_MASK).toInt()
        if (tagLong < 1L || tagLong > MAX_FIELD_NUMBER) {
            return ProtoFrame.Malformed("Invalid protobuf field tag: $tagLong")
        }
        return readFrameByWireType(tagLong.toInt(), wireType, key.byteCount, recordTag)
    }

    private fun checkEndOfStream(): ProtoFrame? = try {
        if (source.exhausted()) ProtoFrame.EndOfStream else null
    } catch (_: EOFException) {
        ProtoFrame.EndOfStream
    } catch (exc: IOException) {
        ProtoFrame.ReadError(exc)
    }

    private fun readFrameByWireType(tag: Int, wireType: Int, keyBytes: Int, recordTag: Int): ProtoFrame = when (wireType) {
        WIRE_TYPE_VARINT -> readVarintFrame(tag, keyBytes)
        WIRE_TYPE_FIXED64 -> readFixedFrame(tag, wireType, keyBytes, FIXED64_BYTES)
        WIRE_TYPE_FIXED32 -> readFixedFrame(tag, wireType, keyBytes, FIXED32_BYTES)
        WIRE_TYPE_LENGTH_DELIMITED -> readLengthDelimitedFrame(tag, keyBytes, recordTag)
        else -> ProtoFrame.Malformed("Unsupported protobuf wire type: $wireType")
    }

    private fun VarintResult.toFrame(isFirstByte: Boolean): ProtoFrame = when (this) {
        VarintResult.CleanEof -> if (isFirstByte) ProtoFrame.EndOfStream else ProtoFrame.TornTail()
        is VarintResult.TornTail -> ProtoFrame.TornTail(
            tornKeyValue = if (isFirstByte) partialValue else null,
        )
        is VarintResult.Malformed -> ProtoFrame.Malformed(reason)
        is VarintResult.ReadError -> ProtoFrame.ReadError(error)
        is VarintResult.Value -> ProtoFrame.Malformed("Unexpected varint value")
    }

    private fun readVarintFrame(tag: Int, keyBytes: Int): ProtoFrame {
        val valRead = readVarint(firstByteOfFrame = false)
        val value = when (valRead) {
            is VarintResult.Value -> valRead
            VarintResult.CleanEof, is VarintResult.TornTail -> return ProtoFrame.TornTail(tornVarintTag = tag)
            is VarintResult.Malformed -> return ProtoFrame.Malformed(valRead.reason)
            is VarintResult.ReadError -> return ProtoFrame.ReadError(valRead.error)
        }
        val totalBytes = keyBytes.toLong() + value.byteCount.toLong()
        if (includeFrameInLimits && exceedsFileLimit(totalBytes)) {
            return ProtoFrame.FileLimitReached
        }
        if (includeFrameInLimits) {
            bytesConsumed += totalBytes
        }
        return ProtoFrame.Varint(tag = tag, value = value.value, frameBytes = totalBytes)
    }

    private fun readFixedFrame(tag: Int, wireType: Int, keyBytes: Int, fixedBytes: Long): ProtoFrame {
        val totalBytes = keyBytes.toLong() + fixedBytes
        if (includeFrameInLimits && exceedsFileLimit(totalBytes)) {
            return ProtoFrame.FileLimitReached
        }
        val skipError = skipExactly(fixedBytes)
        if (skipError != null) {
            return skipError
        }
        if (includeFrameInLimits) {
            bytesConsumed += totalBytes
        }
        return ProtoFrame.Skipped(tag = tag, wireType = wireType, frameBytes = totalBytes)
    }

    private fun readLengthDelimitedFrame(tag: Int, keyBytes: Int, recordTag: Int): ProtoFrame {
        val lengthResult = when (val lenRead = readVarint(firstByteOfFrame = false)) {
            is VarintResult.Value -> lenRead
            else -> return lenRead.toFrame(isFirstByte = false)
        }
        val declaredLen = lengthResult.value
        val headerBytes = keyBytes.toLong() + lengthResult.byteCount.toLong()
        if (declaredLen < 0L) {
            return ProtoFrame.Malformed("Invalid negative length-delimited frame length: $declaredLen")
        }
        val totalBytes = if (declaredLen > Long.MAX_VALUE - headerBytes) Long.MAX_VALUE else headerBytes + declaredLen
        if (isOversizedRecord(tag, recordTag, declaredLen, headerBytes)) {
            return handleOversizedRecord(tag, declaredLen, headerBytes, totalBytes)
        }
        if (!fitsWithinFileLimit(tag, recordTag, declaredLen, headerBytes)) {
            return if (includeFrameInLimits) {
                probeExceedingFileLimit(headerBytes, maxFileBytes - bytesConsumed)
            } else {
                ProtoFrame.FileLimitReached
            }
        }
        if (tag != recordTag) {
            return skipLengthDelimitedFrame(tag, declaredLen, totalBytes)
        }
        val chargedBytes = if (includeFrameInLimits) totalBytes else declaredLen
        return readLengthDelimitedPayload(tag, declaredLen, totalBytes, chargedBytes)
    }

    private fun isOversizedRecord(
        tag: Int,
        recordTag: Int,
        declaredLen: Long,
        headerBytes: Long,
    ): Boolean {
        if (tag != recordTag) {
            return false
        }
        return if (includeFrameInLimits) {
            headerBytes > maxRecordBytes || declaredLen > maxRecordBytes - headerBytes
        } else {
            declaredLen > maxRecordBytes
        }
    }

    private fun fitsWithinFileLimit(
        tag: Int,
        recordTag: Int,
        declaredLen: Long,
        headerBytes: Long,
    ): Boolean = if (includeFrameInLimits) {
        val remainingBudget = maxFileBytes - bytesConsumed
        headerBytes <= remainingBudget && declaredLen <= remainingBudget - headerBytes
    } else {
        tag != recordTag || !exceedsFileLimit(declaredLen)
    }

    private fun handleOversizedRecord(
        tag: Int,
        declaredLen: Long,
        headerBytes: Long,
        totalBytes: Long,
    ): ProtoFrame {
        if (!skipOversizedRecords) {
            return ProtoFrame.OversizedLengthDelimited(tag = tag, frameBytes = totalBytes)
        }
        if (includeFrameInLimits) {
            val remainingBudget = maxFileBytes - bytesConsumed
            if (headerBytes > remainingBudget || declaredLen > remainingBudget - headerBytes) {
                return probeExceedingFileLimit(headerBytes, remainingBudget)
            }
        }
        val skipError = skipExactly(declaredLen)
        if (skipError != null) {
            return skipError
        }
        val chargedBytes = if (includeFrameInLimits) totalBytes else declaredLen
        bytesConsumed += chargedBytes
        return ProtoFrame.OversizedLengthDelimited(tag = tag, frameBytes = totalBytes)
    }

    private fun probeExceedingFileLimit(headerBytes: Long, remainingBudget: Long): ProtoFrame {
        if (headerBytes > remainingBudget) {
            return ProtoFrame.FileLimitReached
        }
        val bytesLeftToLimit = remainingBudget - headerBytes
        val skipError = skipExactly(bytesLeftToLimit)
        if (skipError != null) {
            return skipError
        }
        val eofCheck = checkEndOfStream()
        return when (eofCheck) {
            ProtoFrame.EndOfStream -> ProtoFrame.TornTail()
            is ProtoFrame.ReadError -> eofCheck
            else -> ProtoFrame.FileLimitReached
        }
    }

    private fun skipLengthDelimitedFrame(tag: Int, declaredLen: Long, totalBytes: Long): ProtoFrame {
        val skipError = skipExactly(declaredLen)
        if (skipError != null) {
            return skipError
        }
        if (includeFrameInLimits) {
            bytesConsumed += totalBytes
        }
        return ProtoFrame.Skipped(tag = tag, wireType = WIRE_TYPE_LENGTH_DELIMITED, frameBytes = totalBytes)
    }

    private fun readLengthDelimitedPayload(tag: Int, declaredLen: Long, totalBytes: Long, chargedBytes: Long): ProtoFrame {
        val payload = try {
            source.readByteString(declaredLen)
        } catch (_: EOFException) {
            return ProtoFrame.TornTail()
        } catch (exc: IOException) {
            return ProtoFrame.ReadError(exc)
        }
        bytesConsumed += chargedBytes
        return ProtoFrame.LengthDelimited(tag = tag, bytes = payload, frameBytes = totalBytes)
    }

    private fun exceedsFileLimit(frameBytes: Long): Boolean =
        frameBytes > maxFileBytes - bytesConsumed

    private fun skipExactly(byteCount: Long): ProtoFrame? {
        var remaining = byteCount
        while (remaining > 0L) {
            val chunk = minOf(remaining, SKIP_CHUNK_BYTES)
            try {
                source.skip(chunk)
            } catch (exc: EOFException) {
                return ProtoFrame.TornTail()
            } catch (exc: IOException) {
                return ProtoFrame.ReadError(exc)
            }
            remaining -= chunk
        }
        return null
    }

    private fun readVarint(firstByteOfFrame: Boolean): VarintResult {
        var result = 0L
        var shift = 0
        var count = 0
        while (shift < 64) {
            val byte = try {
                source.readByte().toInt() and 0xFF
            } catch (exc: EOFException) {
                return if (firstByteOfFrame && count == 0) {
                    VarintResult.CleanEof
                } else {
                    VarintResult.TornTail(result)
                }
            } catch (exc: IOException) {
                return VarintResult.ReadError(exc)
            }
            count++
            if (shift == 63 && byte > 1) {
                return VarintResult.Malformed("Malformed varint: 10th byte overflow")
            }
            result = result or ((byte and 0x7F).toLong() shl shift)
            if ((byte and 0x80) == 0) {
                return VarintResult.Value(result, count)
            }
            shift += 7
        }
        return VarintResult.Malformed("Malformed varint: exceeded 10 bytes")
    }

    private sealed class VarintResult {
        data class Value(val value: Long, val byteCount: Int) : VarintResult()
        object CleanEof : VarintResult()
        data class TornTail(val partialValue: Long) : VarintResult()
        data class Malformed(val reason: String) : VarintResult()
        data class ReadError(val error: IOException) : VarintResult()
    }

    companion object {
        const val WIRE_TYPE_VARINT: Int = 0
        const val WIRE_TYPE_FIXED64: Int = 1
        const val WIRE_TYPE_LENGTH_DELIMITED: Int = 2
        const val WIRE_TYPE_FIXED32: Int = 5

        private const val WIRE_TYPE_MASK: Long = 0x7L
        private const val MAX_FIELD_NUMBER: Long = (1L shl 29) - 1L
        private const val FIXED32_BYTES: Long = 4L
        private const val FIXED64_BYTES: Long = 8L
        private const val SKIP_CHUNK_BYTES: Long = 8192L

        fun encodeLengthDelimitedFrame(tag: Int, payload: ByteArray): ByteArray {
            val key = (tag shl 3) or WIRE_TYPE_LENGTH_DELIMITED
            val keyLen = varintSize(key.toLong())
            val lenLen = varintSize(payload.size.toLong())
            val out = ByteArray(keyLen + lenLen + payload.size)
            var pos = writeVarint(out, 0, key.toLong())
            pos = writeVarint(out, pos, payload.size.toLong())
            System.arraycopy(payload, 0, out, pos, payload.size)
            return out
        }

        private fun varintSize(value: Long): Int {
            var v = value
            var size = 1
            while ((v and -128L) != 0L) {
                size++
                v = v ushr 7
            }
            return size
        }

        private fun writeVarint(out: ByteArray, startOffset: Int, value: Long): Int {
            var v = value
            var pos = startOffset
            while ((v and -128L) != 0L) {
                out[pos++] = ((v and 0x7FL) or 0x80L).toByte()
                v = v ushr 7
            }
            out[pos++] = (v and 0x7FL).toByte()
            return pos
        }
    }
}
