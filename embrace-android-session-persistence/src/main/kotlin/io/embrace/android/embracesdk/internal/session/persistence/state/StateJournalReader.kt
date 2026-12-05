package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.persistence.FileSessionPartSource
import io.embrace.android.embracesdk.internal.session.persistence.MAX_PART_FILE_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.MAX_RECORD_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartFile
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartSource
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalChangeProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalCloseProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalLimitProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalOpeningProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalRecordProto
import okio.BufferedSource
import okio.ByteString
import java.io.File
import java.io.IOException

/**
 * Reads a session part's journal back, keeping everything that can be used.
 *
 * A journal's first record decides whether it can be used at all. After it, a record that is whole and cannot be
 * used is dropped alone and reported, and the read goes on, so that one bad record does not cost the rest.
 */
class StateJournalReader internal constructor(
    private val errorHandler: ErrorHandler,
    private val maxBytes: Long,
    private val maxRecordBytes: Long,
) {

    constructor(errorHandler: ErrorHandler) : this(errorHandler, MAX_PART_FILE_BYTES, MAX_RECORD_BYTES)

    /**
     * Reads the journal in [partDirectory], the folder of one stored session part.
     */
    fun read(partDirectory: File): StateJournalReadResult = read(FileSessionPartSource(partDirectory))

    fun read(source: SessionPartSource): StateJournalReadResult {
        // whatever keeps the file from being opened, there is nothing to read: an existence check ahead of it can be
        // out of date by the time of the open
        val opened = try {
            source.open(SessionPartFile.STATE_JOURNAL)
        } catch (exc: IOException) {
            null
        } ?: return StateJournalReadResult.NoJournal
        return opened.use(::read)
    }

    private fun read(source: BufferedSource): StateJournalReadResult {
        // looked at before the frame is consumed: a first frame with no end is what a kill leaves only where its
        // bytes could still have become the version. Any other is content that was never a journal's start
        val mayBeVersion = startsLikeVersion(source.peek())
        val frames = ProtoFrameReader(source, maxBytes, maxRecordBytes)
        return when (val version = frames.next()) {
            ProtoFrame.End -> StateJournalReadResult.NoJournal
            ProtoFrame.CutShort, ProtoFrame.PastLimit -> if (mayBeVersion) {
                StateJournalReadResult.NoJournal
            } else {
                StateJournalReadResult.Unusable
            }
            is ProtoFrame.Varint -> if (version.fieldNumber == VERSION_FIELD && version.value == READ_VERSION) {
                readRecords(frames)
            } else {
                StateJournalReadResult.Unusable
            }
            else -> StateJournalReadResult.Unusable
        }
    }

    /**
     * Whether [head] holds the key of the version field or the beginning of one. The key can be encoded in more
     * bytes than it needs, as any varint can.
     */
    private fun startsLikeVersion(head: BufferedSource): Boolean {
        return try {
            var expected = VERSION_KEY
            repeat(MAX_VARINT_BYTES) {
                if (head.exhausted()) {
                    return true
                }
                val byte = head.readByte().toInt()
                if (byte and VARINT_PAYLOAD_MASK != expected) {
                    return false
                }
                if (byte and VARINT_CONTINUATION_BIT == 0) {
                    return true
                }
                expected = 0
            }
            false
        } catch (exc: IOException) {
            // the frame reader meets the same failure and reports it
            true
        }
    }

    private fun readRecords(frames: ProtoFrameReader): StateJournalReadResult {
        val opening = when (val first = frames.next()) {
            ProtoFrame.End, ProtoFrame.CutShort, ProtoFrame.PastLimit -> return StateJournalReadResult.NoJournal
            is ProtoFrame.Failed -> return StateJournalReadResult.Unusable
            is ProtoFrame.Record -> {
                val record = if (first.fieldNumber == RECORD_FIELD) decode(first.bytes) else null
                when {
                    record == null -> return unusableFirstRecord("The first record does not decode")
                    record.opening != null -> record.opening
                    else -> return StateJournalReadResult.Unusable
                }
            }
            else -> return unusableFirstRecord("The first record is not a record this version knows")
        }
        return readAfterOpening(frames, opening)
    }

    private fun readAfterOpening(frames: ProtoFrameReader, opening: StateJournalOpeningProto): StateJournalReadResult {
        val reading = Reading(opening.sequence)
        var more = true
        while (more) {
            more = take(frames.next(), reading)
        }
        val contents = StateJournalContents(
            opening = opening,
            changes = reading.changes,
            limits = reading.limits,
            close = reading.close,
            showsStop = reading.showsStop || reading.readFailed,
        )
        return StateJournalReadResult.Read(contents, reading.readFailed)
    }

    /**
     * @return whether there is more to read
     */
    private fun take(frame: ProtoFrame, reading: Reading): Boolean = when (frame) {
        ProtoFrame.End, ProtoFrame.CutShort, ProtoFrame.PastLimit -> false
        is ProtoFrame.Failed -> {
            reading.readFailed = true
            false
        }
        ProtoFrame.Malformed -> {
            track(SdkErrorType.StateJournalDecodeFail, "A frame has no end that can be found")
            reading.readFailed = true
            false
        }
        is ProtoFrame.Oversized -> {
            track(SdkErrorType.StateJournalDecodeFail, "A record is larger than a record may be")
            true
        }
        is ProtoFrame.Varint, is ProtoFrame.Fixed -> {
            trackUnknownFrame()
            true
        }
        is ProtoFrame.Record -> if (frame.fieldNumber == RECORD_FIELD) {
            takeRecord(decode(frame.bytes), reading)
        } else {
            trackUnknownFrame()
            true
        }
    }

    /**
     * @return whether there is more to read: false after a close or stop record, where reading ends
     */
    private fun takeRecord(record: StateJournalRecordProto?, reading: Reading): Boolean {
        val change = record?.change
        when {
            change != null -> reading.takeChange(change)
            record?.limit != null -> reading.limits.add(record.limit)
            record?.close != null -> reading.close = record.close
            record?.stop != null -> reading.showsStop = true
            // a second opening is no record a journal holds after its first
            else -> track(SdkErrorType.StateJournalDecodeFail, "A record does not decode")
        }
        return reading.close == null && !reading.showsStop
    }

    private fun Reading.takeChange(change: StateJournalChangeProto) {
        if (change.sequence > lastSequence) {
            lastSequence = change.sequence
            changes.add(change)
        } else {
            track(SdkErrorType.StateJournalOutOfOrderFail, "A change's number does not exceed its predecessor's")
        }
    }

    /**
     * The record held by [bytes], or null if they are not a record of a kind this version knows.
     */
    private fun decode(bytes: ByteString): StateJournalRecordProto? {
        val record = try {
            StateJournalRecordProto.ADAPTER.decode(bytes)
        } catch (exc: Exception) {
            return null
        }
        val known = record.opening != null || record.change != null || record.limit != null ||
            record.close != null || record.stop != null
        return record.takeIf { known }
    }

    private fun unusableFirstRecord(message: String): StateJournalReadResult {
        track(SdkErrorType.StateJournalDecodeFail, message)
        return StateJournalReadResult.Unusable
    }

    private fun trackUnknownFrame() = track(SdkErrorType.StateJournalUnknownFrameFail, "A frame is not a record")

    private fun track(type: SdkErrorType, message: String) {
        errorHandler.trackSdkError(type, IOException(message))
    }

    /**
     * What has been read of a journal after its opening.
     */
    private class Reading(var lastSequence: Long) {
        val changes = ArrayList<StateJournalChangeProto>()
        val limits = ArrayList<StateJournalLimitProto>()
        var close: StateJournalCloseProto? = null
        var showsStop = false
        var readFailed = false
    }

    private companion object {
        const val VERSION_FIELD = 1

        // field 1 with the varint wire type
        const val VERSION_KEY = VERSION_FIELD shl 3
        const val MAX_VARINT_BYTES = 10
        const val VARINT_PAYLOAD_MASK = 0x7f
        const val VARINT_CONTINUATION_BIT = 0x80
        const val RECORD_FIELD = 2
        const val READ_VERSION = 1L
    }
}
