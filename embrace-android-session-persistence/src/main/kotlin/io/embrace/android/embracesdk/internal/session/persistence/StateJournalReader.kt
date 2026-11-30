package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import okio.BufferedSource
import java.io.IOException

internal const val UNDECODABLE_STATE_JOURNAL_ENTRY_MSG = "State journal entry could not be decoded"
internal const val UNUSABLE_STATE_JOURNAL_MSG = "State journal could not be used"

/**
 * What a session part's state journal holds, as far as it could be read.
 */
class StateJournalContents(
    val opening: StateJournalRecord.Opening,

    /**
     * Listed changes, ascending by sequence number.
     */
    val changes: List<StateJournalRecord.Change>,
    val limits: List<StateJournalRecord.LimitReached>,

    /**
     * The journal's last entry, or null if the journal was never ended: the process died first, or the writer gave up on it.
     */
    val close: StateJournalRecord.Close?,

    /**
     * Whether the journal itself shows that writing stopped while its process was still running: it ends in the writer's stop
     * marker, or holds an entry that could not be decoded or a change that is out of order. Changes made after that point are
     * missing even though the process went on.
     */
    val stoppedWhileRunning: Boolean,
) {

    /**
     * The highest sequence number anything in the journal mentions.
     */
    val highestSequence: Long
        get() {
            var highest = opening.sequence
            changes.lastOrNull()?.let { highest = maxOf(highest, it.sequence) }
            for (limit in limits) {
                highest = maxOf(highest, limit.sequence)
            }
            close?.let { highest = maxOf(highest, it.lastSequence) }
            return highest
        }
}

/**
 * The outcome of reading a session part's state journal.
 */
sealed class StateJournalRead {

    /**
     * There is nothing to read: no file, an empty one, or one that was cut off before its first entry was whole.
     */
    object Absent : StateJournalRead()

    /**
     * The file exists but its content is unusable.
     */
    class Unusable(val cause: Throwable) : StateJournalRead()

    /**
     * The journal was read. [corruption] is set if reading stopped at an entry that was whole and could not be decoded.
     */
    class Readable(val contents: StateJournalContents, val corruption: Throwable?) : StateJournalRead()
}

/**
 * Reads the state journal [source] holds, an entry at a time, stopping at the first entry that cannot be read.
 */
internal fun readStateJournal(
    source: BufferedSource,
    maxBytes: Long = MAX_PART_FILE_BYTES,
    maxRecordBytes: Long = MAX_RECORD_BYTES,
): StateJournalRead {
    return try {
        StateJournalDecoder(SpanCollectionReader(source, maxBytes, maxRecordBytes)).read()
    } catch (exc: Exception) {
        StateJournalRead.Unusable(exc)
    }
}

private class StateJournalDecoder(private val frames: SpanCollectionReader) {

    private var versioned = false
    private var opening: StateJournalRecord.Opening? = null
    private val changes = ArrayList<StateJournalRecord.Change>()
    private val limits = ArrayList<StateJournalRecord.LimitReached>()
    private var close: StateJournalRecord.Close? = null
    private var stoppedWhileRunning = false
    private var corruption: Throwable? = null
    private var unusable: Throwable? = null

    fun read(): StateJournalRead {
        var reading = true
        while (reading) {
            reading = readFrame()
        }
        unusable?.let { return StateJournalRead.Unusable(it) }
        val first = opening
        if (first == null) {
            // nothing whole was read. If that is because an entry would not decode, the journal is there and unusable
            val fault = corruption ?: frames.corruption
            return if (fault != null) StateJournalRead.Unusable(fault) else StateJournalRead.Absent
        }
        return StateJournalRead.Readable(
            StateJournalContents(first, changes, limits, close, stoppedWhileRunning),
            corruption ?: frames.corruption,
        )
    }

    private fun readFrame(): Boolean {
        val tag = frames.nextTag() ?: return endOfFrames()
        return when (tag) {
            STATE_JOURNAL_VERSION_TAG -> readVersion()
            STATE_JOURNAL_ENTRY_TAG -> readEntry()
            else -> frames.skipFrame()
        }
    }

    /**
     * Reading ran out of frames. A frame that could not be followed at all is a fault in a journal that is otherwise there.
     */
    private fun endOfFrames(): Boolean {
        if (frames.corruption != null && opening != null) {
            stoppedWhileRunning = true
        }
        return false
    }

    private fun readVersion(): Boolean {
        val version = frames.readVarint32() ?: return false
        if (version !in STATE_JOURNAL_OLDEST_READABLE_VERSION..STATE_JOURNAL_FORMAT_VERSION) {
            unusable = IOException(UNSUPPORTED_VERSION_MSG)
            return false
        }
        versioned = true
        return true
    }

    private fun readEntry(): Boolean {
        if (!versioned) {
            unusable = IOException(UNSUPPORTED_VERSION_MSG)
            return false
        }
        val bytes = frames.readRecord()
        if (bytes == null) {
            // an entry cut short by a dying process is expected. One that claims to be larger than any entry can be is not
            if (frames.stoppedAtLimit) {
                return undecodable(IOException(OVERSIZED_STATE_JOURNAL_ENTRY_MSG))
            }
            return endOfFrames()
        }
        val entry = try {
            StateJournalEntryProto.ADAPTER.decode(bytes)
        } catch (exc: Exception) {
            return undecodable(exc)
        }
        return accept(entry)
    }

    private fun accept(entry: StateJournalEntryProto): Boolean {
        val first = opening
        if (first == null) {
            val openingProto = entry.opening
            if (openingProto == null) {
                unusable = IOException(UNUSABLE_STATE_JOURNAL_MSG)
                return false
            }
            opening = openingProto.toRecord()
            return true
        }
        entry.change?.let { proto ->
            val last = changes.lastOrNull()?.sequence ?: first.sequence
            if (proto.sequence <= last) {
                // numbers only ever go up, so everything from here on cannot be trusted
                stoppedWhileRunning = true
                return false
            }
            changes.add(proto.toRecord())
            return true
        }
        entry.limit_reached?.let {
            limits.add(it.toRecord())
            return true
        }
        entry.close?.let {
            close = it.toRecord()
            return false
        }
        if (entry.stop != null) {
            stoppedWhileRunning = true
            return false
        }
        // an entry of a kind this SDK does not know, or a second opening
        return undecodable(IOException(UNDECODABLE_STATE_JOURNAL_ENTRY_MSG))
    }

    private fun undecodable(cause: Throwable): Boolean {
        corruption = corruption ?: cause
        if (opening != null) {
            stoppedWhileRunning = true
        }
        return false
    }
}
