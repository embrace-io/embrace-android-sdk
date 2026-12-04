package io.embrace.android.embracesdk.internal.session.persistence

import okio.BufferedSource
import okio.ByteString
import java.io.IOException

/**
 * Reads the records of an append-only collection of spans on top of [ProtoFrameReader]. Frames are
 * pulled one at a time, so each caller can apply its own limits before the next is consumed.
 *
 * Reading stops at the end of the collection, at a limit, or at a frame that cannot be followed.
 */
internal class SpanCollectionReader(
    source: BufferedSource,
    maxBytes: Long,
    maxRecordBytes: Long,
) {
    private val frameReader = ProtoFrameReader(
        source = source,
        maxFileBytes = maxBytes,
        maxRecordBytes = maxRecordBytes,
        includeFrameInLimits = false,
        skipOversizedRecords = false,
    )

    private var currentFrame: ProtoFrame? = null

    /** Whether reading stopped at a limit rather than at the end of what was written. */
    var stoppedAtLimit: Boolean = false
        private set

    /** The failure that stopped reading, if the frames could no longer be followed. */
    var corruption: IOException? = null
        private set

    /** The tag of the next frame, or null once there is no further frame to read. */
    fun nextTag(): Int? {
        val frame = frameReader.nextFrame(SPAN_COLLECTION_RECORD_TAG)
        currentFrame = frame
        return when (frame) {
            is ProtoFrame.Varint -> frame.tag
            is ProtoFrame.LengthDelimited -> frame.tag
            is ProtoFrame.OversizedLengthDelimited -> frame.tag
            is ProtoFrame.Skipped -> frame.tag
            ProtoFrame.EndOfStream, is ProtoFrame.TornTail -> null
            ProtoFrame.FileLimitReached -> {
                stoppedAtLimit = true
                null
            }
            is ProtoFrame.Malformed -> {
                recordCorruption(IOException(frame.reason))
                null
            }
            is ProtoFrame.ReadError -> {
                recordCorruption(frame.error)
                null
            }
        }
    }

    /** Skips the frame just announced, which is not charged against the size budget. */
    fun skipFrame(): Boolean {
        val frame = currentFrame ?: return false
        currentFrame = null
        return frame is ProtoFrame.Varint ||
            frame is ProtoFrame.LengthDelimited ||
            frame is ProtoFrame.Skipped
    }

    /** The varint held by the frame just announced. */
    fun readVarint32(): Int? {
        val frame = currentFrame
        currentFrame = null
        return when (frame) {
            is ProtoFrame.Varint -> frame.value.toInt()
            else -> {
                recordCorruption(IOException("Expected varint frame"))
                null
            }
        }
    }

    /** The 64-bit varint held by the frame just announced. */
    fun readVarint64(): Long? {
        val frame = currentFrame
        currentFrame = null
        return when (frame) {
            is ProtoFrame.Varint -> frame.value
            else -> {
                recordCorruption(IOException("Expected 64-bit varint frame"))
                null
            }
        }
    }

    /**
     * The record held by the frame just announced, or null if it is torn, corrupt, or past a limit.
     */
    fun readRecord(): ByteString? {
        val frame = currentFrame
        currentFrame = null
        return when (frame) {
            is ProtoFrame.LengthDelimited -> frame.bytes
            is ProtoFrame.OversizedLengthDelimited -> {
                stoppedAtLimit = true
                null
            }
            else -> {
                recordCorruption(IOException("Expected length-delimited record frame"))
                null
            }
        }
    }

    private fun recordCorruption(exc: IOException) {
        corruption = corruption ?: exc
    }
}
