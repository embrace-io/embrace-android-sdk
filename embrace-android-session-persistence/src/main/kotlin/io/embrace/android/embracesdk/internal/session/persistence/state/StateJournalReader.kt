package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.session.persistence.FrameReader
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import okio.BufferedSource
import java.io.IOException
import java.net.ProtocolException

/**
 * Decodes a state journal record by record, for as far as the file can be followed.
 *
 * A trailing partial record is normal after process death and ends the read silently. A complete frame after the
 * opening that holds nothing usable is passed over on its own, and the records behind it are still read: the journal
 * that comes back says what was passed over. Only a frame whose end cannot be located, or a failing read, ends the
 * read early.
 */
internal class StateJournalReader(
    source: BufferedSource,
    maxBytes: Long,
    private val maxRecordBytes: Long,
) {
    private val frames = FrameReader(source, maxBytes, maxRecordBytes)

    /** How much of the size a part's file may have is still to be read. */
    private var unread = maxBytes

    fun read(): StateJournalRead {
        if (!frames.peekFrame()) {
            return endedBeforeFirstRecord()
        }
        // the version is part of the file, so it takes its share of the size a file may have
        unread -= frames.peekedFrameBytes
        val versionTag = frames.nextTag() ?: return endedBeforeFirstRecord()
        if (versionTag != StateJournalFormat.VERSION_TAG) {
            // records with no version before them cannot be told to be ones this SDK reads
            return StateJournalRead.Unread(null)
        }
        val version = frames.readVarint32() ?: return endedBeforeFirstRecord()
        if (version != StateJournalFormat.VERSION) {
            return StateJournalRead.Unread(null)
        }
        return when (val first = readRecord()) {
            RecordRead.CutShort -> StateJournalRead.NoJournal
            RecordRead.Failed -> StateJournalRead.Unread(null)
            is RecordRead.Unusable -> StateJournalRead.Unread(first.failure)
            is RecordRead.Decoded -> when (val opening = first.record) {
                is StateJournalRecord.Opening -> StateJournalRead.Read(readAfter(opening))
                else -> StateJournalRead.Unread(null)
            }
        }
    }

    private fun endedBeforeFirstRecord(): StateJournalRead =
        if (frames.corruption == null) StateJournalRead.NoJournal else StateJournalRead.Unread(null)

    private fun readAfter(opening: StateJournalRecord.Opening): DecodedStateJournal {
        val assembly = Assembly(opening)
        var reading = true
        while (reading) {
            reading = assembly.takes(readRecord())
        }
        return assembly.journal()
    }

    private fun readRecord(): RecordRead {
        if (!frames.peekFrame()) {
            return noFrame()
        }
        val frameBytes = frames.peekedFrameBytes
        if (frameBytes > unread) {
            // nothing beyond the size a part's file may have is read, so the file is taken to end here
            return RecordRead.CutShort
        }
        unread -= frameBytes
        val isRecord = frames.peekedTag == StateJournalFormat.RECORD_TAG && frames.peekedLengthDelimited
        if (!isRecord || frameBytes > maxRecordBytes) {
            return passOver(isRecord)
        }
        frames.nextTag() ?: return ended()
        return decodeRecord()
    }

    /** What it means that no whole frame header is next. */
    private fun noFrame(): RecordRead = when (val corruption = frames.corruption) {
        null -> RecordRead.CutShort
        // bytes that are there and do not lead to the end of a frame, as against a read that failed
        is ProtocolException -> RecordRead.Unusable(DroppedStateRecord.Kind.UNDECODABLE, corruption, endFound = false)
        else -> RecordRead.Failed
    }

    /** Leaves the frame just peeked unread. Its size is never trusted with memory. */
    private fun passOver(isRecord: Boolean): RecordRead = when {
        !frames.passOverPeekedFrame() -> ended()
        isRecord -> RecordRead.Unusable(DroppedStateRecord.Kind.UNDECODABLE, IOException(OVERSIZED_RECORD_MSG))
        else -> RecordRead.Unusable(DroppedStateRecord.Kind.UNKNOWN_FRAME, IOException(UNKNOWN_FRAME_MSG))
    }

    private fun decodeRecord(): RecordRead {
        val bytes = frames.readRecord() ?: return ended()
        val record = try {
            StateRecordProto.ADAPTER.decode(bytes).toRecord()
        } catch (exc: Exception) {
            return RecordRead.Unusable(DroppedStateRecord.Kind.UNDECODABLE, exc)
        }
        return if (record == null) {
            RecordRead.Unusable(DroppedStateRecord.Kind.UNDECODABLE, IOException(UNKNOWN_RECORD_MSG))
        } else {
            RecordRead.Decoded(record)
        }
    }

    /** How a read ended that found no more of a frame whose header was whole. */
    private fun ended(): RecordRead = if (frames.corruption == null) RecordRead.CutShort else RecordRead.Failed

    /**
     * What became of reading one record.
     */
    private sealed class RecordRead {

        /** The file ends inside the record, or just before it. */
        object CutShort : RecordRead()

        /** An I/O error, as opposed to end of file. */
        object Failed : RecordRead()

        /**
         * A frame that holds nothing this SDK can use. [endFound] says whether the read got past it, which it cannot
         * do if the frame's own header does not say where it ends.
         */
        class Unusable(
            val kind: DroppedStateRecord.Kind,
            val failure: Throwable,
            val endFound: Boolean = true,
        ) : RecordRead()

        class Decoded(val record: StateJournalRecord) : RecordRead()
    }

    /**
     * The journal as the records after its opening build it up, one at a time.
     */
    private class Assembly(private val opening: StateJournalRecord.Opening) {
        private val changes = ArrayList<StateJournalRecord.Change>()
        private val limits = ArrayList<StateJournalRecord.LimitReached>()
        private val dropped = ArrayList<DroppedStateRecord>()
        private var close: StateJournalRecord.Close? = null
        private var stopShown = false
        private var readFailed = false
        private var lastSequence = opening.sequence

        /**
         * Takes what was read of the next record, and returns whether the read goes on to the one after it.
         */
        fun takes(read: RecordRead): Boolean = when (read) {
            RecordRead.CutShort -> false
            RecordRead.Failed -> failed()
            is RecordRead.Unusable -> {
                drop(read.kind, read.failure)
                // with no end to resume from, the rest of the file is lost as it is to a failing read
                read.endFound || failed()
            }
            is RecordRead.Decoded -> takes(read.record)
        }

        fun journal() = DecodedStateJournal(opening, changes, limits, close, stopShown, dropped, readFailed)

        private fun takes(record: StateJournalRecord): Boolean = when (record) {
            is StateJournalRecord.Change -> if (record.sequence > lastSequence) {
                changes += record
                lastSequence = record.sequence
                true
            } else {
                // numbers only go up, so this record is not where it was written
                drop(DroppedStateRecord.Kind.OUT_OF_ORDER, IOException(OUT_OF_ORDER_MSG))
            }
            is StateJournalRecord.LimitReached -> {
                limits += record
                true
            }
            is StateJournalRecord.Close -> {
                // whatever follows a close was not written by a part that ended
                close = record
                false
            }
            StateJournalRecord.Stop -> {
                stopShown = true
                false
            }
            // a part has one opening, and a later one cannot be told from a record that decoded wrongly
            is StateJournalRecord.Opening -> drop(DroppedStateRecord.Kind.UNDECODABLE, IOException(SECOND_OPENING_MSG))
        }

        private fun drop(kind: DroppedStateRecord.Kind, failure: Throwable): Boolean {
            dropped += DroppedStateRecord(kind, failure)
            return true
        }

        private fun failed(): Boolean {
            readFailed = true
            stopShown = true
            return false
        }
    }

    private companion object {
        const val UNKNOWN_FRAME_MSG = "State journal holds a frame that is not a record"
        const val UNKNOWN_RECORD_MSG = "Unrecognized state journal record type"
        const val OVERSIZED_RECORD_MSG = "State journal holds a record over the maximum size"
        const val SECOND_OPENING_MSG = "State journal holds a second opening record"
        const val OUT_OF_ORDER_MSG = "State journal holds a change numbered at or below the one before it"
    }
}
