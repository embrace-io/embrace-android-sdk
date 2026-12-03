package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.session.persistence.FrameReader
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import okio.BufferedSource
import java.io.IOException
import java.net.ProtocolException

/**
 * Decodes a state journal record by record, ending at the first unusable one.
 *
 * A trailing partial record is normal after process death and is ignored silently. A complete record that is corrupt
 * or out of sequence is an error: decoding ends there and the journal is flagged as stopped.
 */
internal class StateJournalReader(
    source: BufferedSource,
    maxBytes: Long,
    maxRecordBytes: Long,
) {
    private val frames = FrameReader(source, maxBytes, maxRecordBytes)

    fun read(): StateJournalRead {
        val versionTag = frames.nextTag() ?: return endedBeforeFirstRecord()
        if (versionTag != StateJournalFormat.VERSION_TAG) {
            // records with no version before them cannot be told to be ones this SDK reads
            return StateJournalRead.Unread(null)
        }
        val version = frames.readVarint32() ?: return endedBeforeFirstRecord()
        if (version != StateJournalFormat.VERSION) {
            return StateJournalRead.Unread(null)
        }
        val firstTag = frames.nextTag() ?: return endedBeforeFirstRecord()
        return when (val first = readRecord(firstTag)) {
            RecordRead.CutShort -> StateJournalRead.NoJournal
            RecordRead.Failed -> StateJournalRead.Unread(null)
            is RecordRead.Undecodable -> StateJournalRead.Unread(first.failure)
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
            reading = assembly.takes(readNext())
        }
        return assembly.journal()
    }

    private fun readNext(): RecordRead {
        val tag = frames.nextTag()
        return when {
            tag != null -> readRecord(tag)
            frames.corruption != null -> RecordRead.Failed
            else -> RecordRead.CutShort
        }
    }

    private fun readRecord(tag: Int): RecordRead {
        if (tag != StateJournalFormat.RECORD_TAG) {
            return RecordRead.Undecodable(IOException(UNKNOWN_FRAME_MSG))
        }
        val bytes = frames.readRecord()
        if (bytes == null) {
            val corruption = frames.corruption
            return when {
                frames.stoppedAtLimit -> RecordRead.Undecodable(IOException(OVERSIZED_RECORD_MSG))
                // a frame that is there and is not laid out as a record, as against a read that failed
                corruption is ProtocolException -> RecordRead.Undecodable(corruption)
                corruption != null -> RecordRead.Failed
                else -> RecordRead.CutShort
            }
        }
        val record = try {
            StateRecordProto.ADAPTER.decode(bytes).toRecord()
        } catch (exc: Exception) {
            return RecordRead.Undecodable(exc)
        }
        return if (record == null) RecordRead.Undecodable(IOException(UNKNOWN_RECORD_MSG)) else RecordRead.Decoded(record)
    }

    /**
     * What became of reading one record.
     */
    private sealed class RecordRead {

        /** The file ends inside the record, or just before it. */
        object CutShort : RecordRead()

        /** An I/O error, as opposed to end of file. */
        object Failed : RecordRead()

        /** The record is all there and is not one this SDK can decode. */
        class Undecodable(val failure: Throwable) : RecordRead()

        class Decoded(val record: StateJournalRecord) : RecordRead()
    }

    /**
     * The journal as the records after its opening build it up, one at a time.
     */
    private class Assembly(private val opening: StateJournalRecord.Opening) {
        private val changes = ArrayList<StateJournalRecord.Change>()
        private val limits = ArrayList<StateJournalRecord.LimitReached>()
        private var close: StateJournalRecord.Close? = null
        private var stopShown = false
        private var undecodable: Throwable? = null
        private var readFailed = false
        private var lastSequence = opening.sequence

        /**
         * Takes what was read of the next record, and returns whether the read goes on to the one after it.
         */
        fun takes(read: RecordRead): Boolean = when (read) {
            RecordRead.CutShort -> false
            RecordRead.Failed -> {
                readFailed = true
                stopped()
            }
            is RecordRead.Undecodable -> {
                undecodable = read.failure
                stopped()
            }
            is RecordRead.Decoded -> takes(read.record)
        }

        fun journal() = DecodedStateJournal(opening, changes, limits, close, stopShown, undecodable, readFailed)

        private fun takes(record: StateJournalRecord): Boolean = when (record) {
            is StateJournalRecord.Change -> if (record.sequence > lastSequence) {
                changes += record
                lastSequence = record.sequence
                true
            } else {
                // numbers only go up, so this record is not where it was written
                stopped()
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
            StateJournalRecord.Stop -> stopped()
            is StateJournalRecord.Opening -> {
                undecodable = IOException(SECOND_OPENING_MSG)
                stopped()
            }
        }

        private fun stopped(): Boolean {
            stopShown = true
            return false
        }
    }

    private companion object {
        const val UNKNOWN_FRAME_MSG = "State journal holds a frame that is not a record"
        const val UNKNOWN_RECORD_MSG = "Unrecognized state journal record type"
        const val OVERSIZED_RECORD_MSG = "State journal holds a record over the maximum size"
        const val SECOND_OPENING_MSG = "State journal holds a second opening record"
    }
}
