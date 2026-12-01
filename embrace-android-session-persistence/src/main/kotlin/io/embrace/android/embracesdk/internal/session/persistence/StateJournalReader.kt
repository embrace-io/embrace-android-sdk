package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import okio.BufferedSource
import okio.buffer
import okio.source
import java.io.File
import java.io.IOException
import java.net.ProtocolException

internal const val UNDECODABLE_STATE_RECORD_MSG = "State journal record does not decode"

/**
 * What reading a session part's state journal gave.
 */
sealed class ReadStateJournal {

    /**
     * There is no journal: no file, or one that ends before its first record does.
     */
    object Absent : ReadStateJournal()

    /**
     * There is a file, and it cannot be used as a journal. [undecodedRecord] is set when the reason is a first frame that is
     * complete and fails to parse, which callers report separately from the file being unusable.
     */
    class Unusable(val cause: Throwable?, val undecodedRecord: Throwable? = null) : ReadStateJournal()

    /**
     * Every record that could be read, from the first one on with none missing in between.
     */
    class Contents internal constructor(
        internal val open: StateJournalOpen,
        internal val changes: List<StateJournalChange>,
        internal val limits: List<StateJournalLimit>,
        internal val close: StateJournalClose?,

        /**
         * Whether the file itself shows that writing ended before the part did.
         */
        val stopped: Boolean,

        /**
         * What ended the read early at a complete frame, if anything did: a frame that fails to parse, has an unknown tag or
         * no known entry, or exceeds a size limit.
         */
        val failure: Throwable?,
    ) : ReadStateJournal() {

        /**
         * Whether the part's end was written.
         */
        val closed: Boolean
            get() = close != null

        /**
         * The highest change number the journal knows of, listed or not.
         */
        val highestSequence: Long
            get() {
                var highest = open.sequence
                changes.lastOrNull()?.let { highest = maxOf(highest, it.sequence) }
                for (limit in limits) {
                    highest = maxOf(highest, limit.sequence)
                }
                close?.let { highest = maxOf(highest, it.last_sequence) }
                return highest
            }

        /**
         * Each state's value after the last change the journal lists, numbered with [highestSequence].
         */
        fun lastListedValues(): StateSnapshot {
            val values = LinkedHashMap<String, StateValue>()
            for (value in open.values) {
                values[value.name] = StateValue.of(value.text, value.generated)
            }
            for (change in changes) {
                values[change.name] = StateValue.of(change.text, change.generated)
            }
            return StateSnapshot.of(highestSequence, values.keys.toList(), values.values.toList())
        }

        /**
         * Names of states to flag as stale: every state in the file when [stopped] or when the global limit was hit, and
         * otherwise the states that have a limit record of their own.
         */
        fun possiblyStaleStates(): Set<String> {
            val named = LinkedHashSet<String>()
            open.values.mapTo(named) { it.name }
            changes.mapTo(named) { it.name }
            if (stopped || limits.any { it.name == null }) {
                return named
            }
            return limits.mapNotNullTo(LinkedHashSet()) { it.name }
        }
    }
}

/**
 * Reads the state journal in [partDir].
 */
fun readStateJournal(partDir: File): ReadStateJournal {
    val file = File(partDir, STATE_JOURNAL_FILE_NAME)
    if (!file.isFile) {
        return ReadStateJournal.Absent
    }
    return try {
        file.source().buffer().use { readStateJournal(it) }
    } catch (failure: Throwable) {
        ReadStateJournal.Unusable(failure)
    }
}

internal fun readStateJournal(
    source: BufferedSource,
    maxBytes: Long = MAX_PART_FILE_BYTES,
    maxRecordBytes: Long = MAX_RECORD_BYTES,
): ReadStateJournal = StateJournalDecoder(SpanCollectionReader(source, maxBytes, maxRecordBytes)).read()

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
        val firstTag = frames.nextTag() ?: return frames.absentOrUndecoded()
        if (firstTag != STATE_JOURNAL_ENTRY_TAG) {
            return undecoded(IOException(UNDECODABLE_STATE_RECORD_MSG))
        }
        val firstBytes = frames.readRecord() ?: return frames.absentOrUndecoded()
        val first = try {
            StateJournalEntry.ADAPTER.decode(firstBytes)
        } catch (exc: Exception) {
            return undecoded(exc)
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
        return ReadStateJournal.Contents(open, changes, limits, close, stopped, failure)
    }

    /**
     * Reads the version frame, returning what the read comes to if the file cannot be followed past it.
     */
    private fun readVersion(): ReadStateJournal? {
        val tag = frames.nextTag() ?: return frames.absentOrUnusable()
        if (tag != STATE_JOURNAL_VERSION_TAG) {
            return ReadStateJournal.Unusable(IOException(UNSUPPORTED_VERSION_MSG))
        }
        val version = frames.readVarint32() ?: return frames.absentOrUnusable()
        return if (version == STATE_JOURNAL_FORMAT_VERSION) {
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
            return frames.failure()?.let(::fail)
        }
        return try {
            StateJournalEntry.ADAPTER.decode(bytes)
        } catch (exc: Exception) {
            fail(exc)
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
}

private const val STATE_JOURNAL_VERSION_TAG = 1
private const val STATE_JOURNAL_ENTRY_TAG = 2

/**
 * Why the frame just asked for was not returned, when that was not simply the file ending.
 */
private fun SpanCollectionReader.failure(): Throwable? = when {
    corruption != null -> corruption
    stoppedAtLimit -> IOException(UNDECODABLE_STATE_RECORD_MSG)
    else -> null
}

private fun SpanCollectionReader.absentOrUnusable(): ReadStateJournal =
    failure()?.let { ReadStateJournal.Unusable(it) } ?: ReadStateJournal.Absent

/**
 * Result for a first frame that could not be returned: [ReadStateJournal.Absent] if the file ended part way through it,
 * [ReadStateJournal.Unusable] with the parse failure attached if its bytes are malformed, and [ReadStateJournal.Unusable]
 * alone if the source failed while it was read.
 */
private fun SpanCollectionReader.absentOrUndecoded(): ReadStateJournal {
    val failure = failure() ?: return ReadStateJournal.Absent

    // the frame reader reports malformed bytes as a ProtocolException. Anything else it caught is the source failing to read
    return if (stoppedAtLimit || failure is ProtocolException) undecoded(failure) else ReadStateJournal.Unusable(failure)
}

private fun undecoded(cause: Throwable): ReadStateJournal = ReadStateJournal.Unusable(cause, undecodedRecord = cause)

private fun StateJournalEntry.hasKnownKind(): Boolean =
    part_open != null || change != null || limit_reached != null || part_close != null || stop != null
