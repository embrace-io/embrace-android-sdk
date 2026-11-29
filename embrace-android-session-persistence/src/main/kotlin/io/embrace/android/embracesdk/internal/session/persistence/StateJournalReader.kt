package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.JournalRecord
import okio.BufferedSource
import okio.buffer
import okio.source
import java.io.File

/**
 * The contents of a session part's journal, as far as it could be read.
 *
 * @param open the state at the start of the part, or `null` if the journal does not begin with it (no change log can be built then)
 * @param changes the changes, in order, ending before the first out-of-order one
 * @param limits each limit reached during the part, in the order first reached
 * @param close the part's closing summary, or `null` if its end was not recorded
 * @param stopped whether the journal stopped early: a stop record, an undecodable record, or an out-of-order change
 */
class StateJournalReadout(
    val open: JournalRecord.Open?,
    val changes: List<JournalRecord.Change>,
    val limits: List<JournalRecord.Limit>,
    val close: JournalRecord.Close?,
    val stopped: Boolean,
) {
    /**
     * Whether the change log is incomplete: no closing summary was recorded, or the journal stopped.
     */
    val truncated: Boolean get() = close == null || stopped

    /**
     * The highest sequence number in the journal: that of the last change, or of the first change a limit refused if that is
     * higher. With neither, the sequence number at the start of the part.
     */
    val highestSeq: Long
        get() = maxOf(open?.seq ?: 0, changes.lastOrNull()?.seq ?: 0, limits.maxOfOrNull { it.seq } ?: 0)
}

/**
 * The outcome of reading a part's journal.
 */
sealed class StateJournalResult {

    /** The part has no journal. */
    object Absent : StateJournalResult()

    /** The journal is of a version this SDK does not read. */
    object UnreadVersion : StateJournalResult()

    class Read(val readout: StateJournalReadout, val decodeFailed: Boolean) : StateJournalResult()
}

/**
 * Reads a session part's journal, stopping at the first record it cannot read. A record cut off by the process dying is not an
 * error and earlier records are kept; a complete record that does not decode ends reading and is reported.
 */
object StateJournalReader {

    fun read(partDir: File): StateJournalResult {
        val file = File(partDir, STATE_JOURNAL_FILE_NAME)
        if (!file.exists()) {
            return StateJournalResult.Absent
        }
        return try {
            file.source().buffer().use(::read)
        } catch (ignored: Exception) {
            StateJournalResult.Absent
        }
    }

    internal fun read(source: BufferedSource): StateJournalResult {
        val header = (nextRecord(source) as? Frame.Record)?.record?.header_ ?: return StateJournalResult.Absent
        if (header.format_version !in READABLE_VERSIONS) {
            return StateJournalResult.UnreadVersion
        }
        val openFrame = nextRecord(source)
        val open = (openFrame as? Frame.Record)?.record?.toModel() as? JournalRecord.Open
            ?: return StateJournalResult.Read(
                StateJournalReadout(null, emptyList(), emptyList(), null, false),
                decodeFailed = openFrame == Frame.Undecodable || openFrame is Frame.Record,
            )
        val scan = Scan(open)
        while (scan.accept(nextRecord(source))) {
            // read records until one ends the journal
        }
        return StateJournalResult.Read(
            StateJournalReadout(open, scan.changes, scan.limits, scan.close, scan.stopped),
            scan.decodeFailed,
        )
    }

    /**
     * The records after the opening one, handled one at a time.
     */
    private class Scan(private val open: JournalRecord.Open) {
        val changes = ArrayList<JournalRecord.Change>()
        val limits = ArrayList<JournalRecord.Limit>()
        var close: JournalRecord.Close? = null
        var stopped = false
        var decodeFailed = false

        /**
         * Handles the record in [frame], returning whether to keep reading.
         */
        fun accept(frame: Frame): Boolean = when (frame) {
            Frame.End, Frame.CutShort -> false
            Frame.Undecodable -> undecodable()
            is Frame.Record -> accept(frame.record.toModel())
        }

        private fun accept(record: JournalRecord?): Boolean = when (record) {
            is JournalRecord.Change -> acceptChange(record)
            is JournalRecord.Limit -> limits.add(record)
            is JournalRecord.Close -> {
                close = record
                false
            }
            JournalRecord.Stop -> stop()
            is JournalRecord.Open, null -> undecodable()
        }

        /**
         * A change whose sequence number is not above the previous one ends the change log, which is then treated as stopped.
         */
        private fun acceptChange(change: JournalRecord.Change): Boolean {
            val previous = changes.lastOrNull()?.seq ?: open.seq
            if (change.seq <= previous) {
                return stop()
            }
            changes.add(change)
            return true
        }

        private fun stop(): Boolean {
            stopped = true
            return false
        }

        private fun undecodable(): Boolean {
            decodeFailed = true
            return stop()
        }
    }

    private sealed class Frame {
        object End : Frame()
        object CutShort : Frame()
        object Undecodable : Frame()
        class Record(val record: StateJournalRecord) : Frame()
    }

    private fun nextRecord(source: BufferedSource): Frame {
        if (source.exhausted()) return Frame.End
        var length = 0L
        var shift = 0
        while (true) {
            if (source.exhausted()) return Frame.CutShort
            val byte = source.readByte().toInt()
            length = length or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) break
            shift += 7
            if (shift > MAX_VARINT_SHIFT) return Frame.Undecodable
        }
        if (length > MAX_RECORD_BYTES) return Frame.Undecodable
        if (!source.request(length)) return Frame.CutShort
        val bytes = source.readByteArray(length)
        return try {
            Frame.Record(StateJournalRecord.ADAPTER.decode(bytes))
        } catch (ignored: Exception) {
            Frame.Undecodable
        }
    }

    private const val MAX_VARINT_SHIFT = 35

    /** The format versions this SDK reads: its own and the previous one, if any. */
    private val READABLE_VERSIONS: IntRange = (STATE_JOURNAL_FORMAT_VERSION - 1).coerceAtLeast(1)..STATE_JOURNAL_FORMAT_VERSION
}
