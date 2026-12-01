package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.internal.session.persistence.MAX_PART_FILE_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.MAX_RECORD_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.SpanCollectionReader
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalChange
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalClose
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalEntry
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalLimit
import io.embrace.android.embracesdk.internal.session.persistence.UNSUPPORTED_VERSION_MSG
import okio.BufferedSource
import okio.buffer
import okio.source
import java.io.File
import java.io.IOException
import java.net.ProtocolException

/**
 * Reads the state journal of a session part.
 */
class StateJournalReader(
    private val maxBytes: Long = MAX_PART_FILE_BYTES,
    private val maxRecordBytes: Long = MAX_RECORD_BYTES,
) {

    /**
     * Reads the state journal in [partDir].
     */
    fun read(partDir: File): ReadStateJournal {
        val file = File(partDir, StateJournalFormat.FILE_NAME)
        if (!file.isFile) {
            return ReadStateJournal.Absent
        }
        return try {
            file.source().buffer().use { read(it) }
        } catch (failure: Throwable) {
            ReadStateJournal.Unusable(failure)
        }
    }

    internal fun read(source: BufferedSource): ReadStateJournal =
        StateJournalDecoder(SpanCollectionReader(source, maxBytes, maxRecordBytes)).read()

    /**
     * Reads a journal one frame at a time, keeping every record up to the first that is cut short, out of place or undecodable.
     */
    private class StateJournalDecoder(private val frames: SpanCollectionReader) {

        private val changes = ArrayList<StateJournalChange>()
        private val limits = ArrayList<StateJournalLimit>()
        private var close: StateJournalClose? = null
        private var stopped = false
        private var failure: Throwable? = null
        private var lastSequence = 0L

        fun read(): ReadStateJournal {
            val unusable = readVersion()
            if (unusable != null) {
                return unusable
            }
            val firstTag = frames.nextTag() ?: return absentOrUndecoded()
            if (firstTag != STATE_JOURNAL_ENTRY_TAG) {
                return undecoded(IOException(UNDECODABLE_STATE_RECORD_MSG))
            }
            val firstBytes = frames.readRecord() ?: return absentOrUndecoded()
            val first = try {
                StateJournalEntry.ADAPTER.decode(firstBytes)
            } catch (exception: Exception) {
                return undecoded(exception)
            }
            val open = first.part_open ?: return if (first.hasKnownKind()) {
                ReadStateJournal.Unusable(IOException("State journal does not start with an opening record"))
            } else {
                undecoded(IOException(UNDECODABLE_STATE_RECORD_MSG))
            }

            lastSequence = open.sequence
            while (close == null && !stopped) {
                val entry = nextEntry() ?: break
                take(entry)
            }
            return StateJournalContents(open, changes, limits, close, stopped, failure)
        }

        private fun readVersion(): ReadStateJournal? {
            val tag = frames.nextTag() ?: return absentOrUnusable()
            if (tag != STATE_JOURNAL_VERSION_TAG) {
                return ReadStateJournal.Unusable(IOException(UNSUPPORTED_VERSION_MSG))
            }
            val version = frames.readVarint32() ?: return absentOrUnusable()
            return if (version == StateJournalFormat.FORMAT_VERSION) {
                null
            } else {
                ReadStateJournal.Unusable(IOException(UNSUPPORTED_VERSION_MSG))
            }
        }

        /**
         * The next entry, or null at the end of the readable part of the file. A truncated final frame is normal for a file
         * whose writer was killed and just ends the read. A complete frame that cannot be used sets [failure] as well.
         */
        private fun nextEntry(): StateJournalEntry? {
            val tag = frames.nextTag()
            val bytes = when (tag) {
                null -> null
                STATE_JOURNAL_ENTRY_TAG -> frames.readRecord()
                else -> return fail(IOException(UNDECODABLE_STATE_RECORD_MSG))
            }
            if (bytes == null) {
                return framesFailure()?.let(::fail)
            }
            return try {
                StateJournalEntry.ADAPTER.decode(bytes)
            } catch (exception: Exception) {
                fail(exception)
            }
        }

        private fun take(entry: StateJournalEntry) {
            val change = entry.change
            val limit = entry.limit_reached
            when {
                // numbers only ever go up, so one that does not is a record out of place and nothing after it is trusted
                change != null -> if (change.sequence <= lastSequence) {
                    stopped = true
                } else {
                    lastSequence = change.sequence
                    changes.add(change)
                }

                limit != null -> limits.add(limit)
                entry.part_close != null -> close = entry.part_close
                entry.stop != null -> stopped = true
                else -> fail(IOException(UNDECODABLE_STATE_RECORD_MSG))
            }
        }

        private fun fail(cause: Throwable): StateJournalEntry? {
            failure = cause
            stopped = true
            return null
        }

        /**
         * Why the frame just asked for was not returned, when that was not simply the file ending.
         */
        private fun framesFailure(): Throwable? = when {
            frames.corruption != null -> frames.corruption
            frames.stoppedAtLimit -> IOException(UNDECODABLE_STATE_RECORD_MSG)
            else -> null
        }

        private fun absentOrUnusable(): ReadStateJournal =
            framesFailure()?.let { ReadStateJournal.Unusable(it) } ?: ReadStateJournal.Absent

        /**
         * Result for a first frame that could not be returned: [ReadStateJournal.Absent] if the file ended part way through it,
         * [ReadStateJournal.Unusable] with the parse failure attached if its bytes are malformed, and [ReadStateJournal.Unusable]
         * alone if the source failed while it was read.
         */
        private fun absentOrUndecoded(): ReadStateJournal {
            val cause = framesFailure() ?: return ReadStateJournal.Absent

            // the frame reader reports malformed bytes as a ProtocolException. Anything else it caught is the source failing to read
            return if (frames.stoppedAtLimit || cause is ProtocolException) undecoded(cause) else ReadStateJournal.Unusable(cause)
        }

        private fun undecoded(cause: Throwable): ReadStateJournal = ReadStateJournal.Unusable(cause, undecodedRecord = cause)

        private fun StateJournalEntry.hasKnownKind(): Boolean =
            part_open != null || change != null || limit_reached != null || part_close != null || stop != null
    }

    private companion object {
        const val UNDECODABLE_STATE_RECORD_MSG = "State journal record does not decode"
        const val STATE_JOURNAL_VERSION_TAG = 1
        const val STATE_JOURNAL_ENTRY_TAG = 2
    }
}
