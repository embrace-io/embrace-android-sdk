package io.embrace.android.embracesdk.internal.state.journal

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.state.StateValue
import java.io.File

/**
 * What reading a session part's journal file gave.
 */
sealed class JournalReadResult {
    /** There is no journal: no file, an empty one, or one a kill cut before its first record was whole. */
    object Absent : JournalReadResult()

    /** A file is there and cannot be used. */
    object Unusable : JournalReadResult()

    class Read(val journal: ReadJournal) : JournalReadResult()
}

/**
 * A journal as read back, up to the first record that could not be read.
 *
 * @param stoppedByWriter the writer appended a stop record
 * @param decodeFailure a whole record did not decode, and reading stopped there
 * @param outOfOrder a change did not follow the number before it, and reading stopped there
 */
class ReadJournal(
    val open: OpenRecord,
    val changes: List<ChangeRecord>,
    val limits: List<LimitRecord>,
    val close: CloseRecord?,
    val stoppedByWriter: Boolean,
    val decodeFailure: Boolean,
    val outOfOrder: Boolean,
) {
    /** Whether the part's end is not in the journal. */
    val cutShort: Boolean get() = close == null || stoppedByWriter || decodeFailure || outOfOrder

    /** Whether the journal shows that its writer stopped while the process lived, or that it could not be read to its end. */
    val showsStop: Boolean get() = stoppedByWriter || decodeFailure || outOfOrder

    /**
     * The highest sequence number the journal holds anywhere.
     */
    fun highestSeq(): Long {
        var highest = open.seq
        changes.lastOrNull()?.let { highest = maxOf(highest, it.seq) }
        limits.forEach { highest = maxOf(highest, it.seq) }
        if (!cutShort) {
            close?.let { highest = maxOf(highest, it.lastSeq) }
        }
        return highest
    }

    /**
     * Each state's last listed value, in the order the states first appear in the journal.
     */
    fun lastListedValues(): LinkedHashMap<String, StateValue> {
        val values = LinkedHashMap<String, StateValue>()
        open.values.forEach { (name, value) -> values[name] = value }
        changes.forEach { values[it.name] = it.value }
        return values
    }

    /**
     * States whose final value cannot be trusted from what the file lists.
     */
    fun staleStates(): Set<String> {
        val all = lastListedValues().keys
        if (showsStop || limits.any { it.name == null }) {
            return all
        }
        return limits.mapNotNullTo(LinkedHashSet()) { it.name }
    }
}

/**
 * Reads journal files.
 */
class JournalReader(
    private val errorHandler: ErrorHandler,
    private val maxRecordBytes: Int = JournalWriter.MAX_RECORD_BYTES,
) {

    fun read(file: File): JournalReadResult {
        val bytes = try {
            if (!file.exists() || file.length() == 0L) {
                return JournalReadResult.Absent
            }
            file.readBytes()
        } catch (exc: Throwable) {
            return JournalReadResult.Unusable
        }
        return read(bytes)
    }

    fun read(bytes: ByteArray): JournalReadResult {
        headerProblem(bytes)?.let { return it }
        val frames = Frames(bytes, JournalCodec.HEADER.size)
        val open = when (val first = frames.next()) {
            Frame.Truncated, Frame.End -> return JournalReadResult.Absent
            is Frame.Bad -> {
                errorHandler.trackSdkError(SdkErrorType.StateJournalDecodeFail, first.cause)
                return JournalReadResult.Unusable
            }
            is Frame.Whole -> first.record as? OpenRecord ?: return JournalReadResult.Unusable
        }
        val body = Body(open.seq)
        var keepReading = true
        while (keepReading) {
            keepReading = body.accept(frames.next())
        }
        return JournalReadResult.Read(
            ReadJournal(open, body.changes, body.limits, body.close, body.stopped, body.decodeFailure, body.outOfOrder),
        )
    }

    /**
     * Returns the result for a file whose header already decides it, or null when records follow a header this SDK reads.
     */
    private fun headerProblem(bytes: ByteArray): JournalReadResult? {
        val header = JournalCodec.HEADER
        return when {
            bytes.size <= header.size -> {
                val isPrefix = bytes.indices.all { bytes[it] == header[it] }
                if (isPrefix) JournalReadResult.Absent else JournalReadResult.Unusable
            }
            !JournalCodec.MAGIC.indices.all { bytes[it] == JournalCodec.MAGIC[it] } -> JournalReadResult.Unusable
            bytes[JournalCodec.MAGIC.size].toInt() != JournalCodec.FORMAT_VERSION -> JournalReadResult.Unusable
            else -> null
        }
    }

    /**
     * Collects the records after the opening, up to the first that cannot be read.
     */
    private inner class Body(private var lastSeq: Long) {
        val changes = ArrayList<ChangeRecord>()
        val limits = ArrayList<LimitRecord>()
        var close: CloseRecord? = null
        var stopped = false
        var decodeFailure = false
        var outOfOrder = false

        /** Takes one frame and returns whether reading goes on. */
        fun accept(frame: Frame): Boolean = when (frame) {
            Frame.End, Frame.Truncated -> false
            is Frame.Bad -> {
                errorHandler.trackSdkError(SdkErrorType.StateJournalDecodeFail, frame.cause)
                decodeFailure = true
                false
            }
            is Frame.Whole -> acceptRecord(frame.record)
        }

        private fun acceptRecord(record: JournalRecord): Boolean = when (record) {
            is ChangeRecord -> {
                if (record.seq <= lastSeq) {
                    outOfOrder = true
                    false
                } else {
                    lastSeq = record.seq
                    changes.add(record)
                    true
                }
            }
            is LimitRecord -> limits.add(record)
            is CloseRecord -> {
                close = record
                false
            }
            StopRecord -> {
                stopped = true
                false
            }
            is OpenRecord -> {
                errorHandler.trackSdkError(SdkErrorType.StateJournalDecodeFail, JournalFormatException("a second opening"))
                decodeFailure = true
                false
            }
        }
    }

    private sealed class Frame {
        object End : Frame()
        object Truncated : Frame()
        class Bad(val cause: Throwable) : Frame()
        class Whole(val record: JournalRecord) : Frame()
    }

    private inner class Frames(private val bytes: ByteArray, private var pos: Int) {

        fun next(): Frame {
            if (pos >= bytes.size) {
                return Frame.End
            }
            var length = 0L
            var shift = 0
            var p = pos
            while (true) {
                if (p >= bytes.size) {
                    return Frame.Truncated
                }
                val b = bytes[p++].toInt() and 0xFF
                length = length or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) {
                    break
                }
                shift += 7
                if (shift > 35) {
                    return Frame.Bad(JournalFormatException("record length too long"))
                }
            }
            if (length > maxRecordBytes) {
                return Frame.Bad(JournalFormatException("record length $length over the limit"))
            }
            if (p + length > bytes.size) {
                return Frame.Truncated
            }
            val body = bytes.copyOfRange(p, p + length.toInt())
            pos = p + length.toInt()
            return try {
                Frame.Whole(JournalCodec.decodeBody(body))
            } catch (exc: Throwable) {
                Frame.Bad(exc)
            }
        }
    }
}
