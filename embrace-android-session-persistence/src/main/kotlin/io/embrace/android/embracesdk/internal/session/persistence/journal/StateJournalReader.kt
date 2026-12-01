package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.internal.session.persistence.MAX_RECORD_BYTES

/**
 * What reading a session part's journal file found.
 */
sealed class JournalReadResult {

    /**
     * No usable journal: the file is missing, empty, has only a version, or is cut off inside its first record
     * (for example when the process is killed just as the journal begins).
     */
    object Absent : JournalReadResult()

    /**
     * A journal file that exists but is unusable: it has an unsupported or missing version, or its first complete
     * record is not an open record. [undecodable] is set where that first record is whole and does not decode.
     */
    class Unread(val reason: String, val undecodable: Boolean = false) : JournalReadResult()

    class Read(val journal: StateJournal) : JournalReadResult()
}

/**
 * The records of a journal that could be read, from what the part opened with up to the first record that could not.
 */
class StateJournal(
    val open: JournalRecord.Open,
    val changes: List<JournalRecord.Change>,
    val limits: List<JournalRecord.LimitReached>,
    val close: JournalRecord.Close?,

    /**
     * True if the journal ended early: a stop record, an undecodable record, or an out-of-order change. Changes after
     * that point are missing.
     */
    val stopped: Boolean,

    /**
     * Whether a record that was all there failed to decode.
     */
    val undecodable: Boolean,
) {

    /**
     * Whether the part's end was recorded, so the change log is whole.
     */
    val isWhole: Boolean
        get() = close != null && !stopped

    /**
     * The highest change number the journal holds: of where it opened, its last listed change, the first change each
     * limit refused, and, where it closed, the last change made.
     */
    val highestSeq: Long
        get() {
            var highest = open.initialSeq
            changes.lastOrNull()?.let { highest = maxOf(highest, it.seq) }
            limits.forEach { highest = maxOf(highest, it.seq) }
            close?.let { highest = maxOf(highest, it.lastSeq) }
            return highest
        }
}

/**
 * Parses a journal file, stopping at the first unreadable record. A truncated final record (for example after a
 * process kill) is tolerated and earlier records are still returned.
 */
object StateJournalReader {

    fun read(bytes: ByteArray?, maxRecordBytes: Long = MAX_RECORD_BYTES): JournalReadResult {
        headerProblem(bytes)?.let { return it }
        return RecordParser(checkNotNull(bytes), maxRecordBytes).parse()
    }

    /**
     * What the start of the file says, where it is not a journal of a version this SDK reads.
     */
    private fun headerProblem(bytes: ByteArray?): JournalReadResult? {
        val headerSize = JournalCodec.HEADER.size
        return when {
            bytes == null || bytes.isEmpty() -> JournalReadResult.Absent
            bytes.size < headerSize -> if (JournalCodec.HEADER.copyOf(bytes.size).contentEquals(bytes)) {
                JournalReadResult.Absent
            } else {
                JournalReadResult.Unread("no version")
            }
            !JournalCodec.hasMagic(bytes) -> JournalReadResult.Unread("no version")
            JournalCodec.versionOf(bytes) !in JournalCodec.READABLE_VERSIONS ->
                JournalReadResult.Unread("version ${JournalCodec.versionOf(bytes)}")
            else -> null
        }
    }

    private class RecordParser(private val bytes: ByteArray, private val maxRecordBytes: Long) {
        private var pos = JournalCodec.HEADER.size
        private var open: JournalRecord.Open? = null
        private val changes = mutableListOf<JournalRecord.Change>()
        private val limits = mutableListOf<JournalRecord.LimitReached>()
        private var close: JournalRecord.Close? = null
        private var stopped = false
        private var undecodable = false
        private var lastSeq = 0L
        private var firstNotOpening = false

        fun parse(): JournalReadResult {
            var reading = true
            while (reading) {
                val record = nextRecord()
                reading = record != null && take(record)
            }
            if (firstNotOpening) {
                return JournalReadResult.Unread("first record is not an opening")
            }
            val opening = open ?: return if (undecodable) {
                JournalReadResult.Unread("first record does not decode", undecodable = true)
            } else {
                JournalReadResult.Absent
            }
            return JournalReadResult.Read(
                StateJournal(
                    open = opening,
                    changes = changes,
                    limits = limits,
                    close = close,
                    stopped = stopped || undecodable,
                    undecodable = undecodable,
                ),
            )
        }

        /**
         * Returns the next complete record, or null at end of data, at a truncated record, or at one that fails to decode.
         */
        private fun nextRecord(): JournalRecord? {
            val start = pos + JournalCodec.LENGTH_BYTES
            if (bytes.size - pos < JournalCodec.LENGTH_BYTES) {
                return null
            }
            val length = JournalCodec.lengthAt(bytes, pos)
            if (length < 0 || length > maxRecordBytes) {
                undecodable = true
                return null
            }
            if (bytes.size - start < length) {
                return null
            }
            // any exception while decoding a record's bytes marks it undecodable
            return try {
                JournalCodec.decode(bytes, start, length).also { pos = start + length }
            } catch (exc: Exception) {
                undecodable = true
                null
            }
        }

        /**
         * Takes [record], and returns whether reading goes on.
         */
        private fun take(record: JournalRecord): Boolean {
            if (open == null) {
                if (record is JournalRecord.Open) {
                    open = record
                    lastSeq = record.initialSeq
                    return true
                }
                firstNotOpening = true
                return false
            }
            when (record) {
                is JournalRecord.Change -> if (record.seq <= lastSeq) {
                    stopped = true
                } else {
                    lastSeq = record.seq
                    changes.add(record)
                }
                is JournalRecord.LimitReached -> limits.add(record)
                is JournalRecord.Close -> close = record
                JournalRecord.Stop -> stopped = true
                is JournalRecord.Open -> undecodable = true
            }
            return !stopped && !undecodable && close == null
        }
    }
}
