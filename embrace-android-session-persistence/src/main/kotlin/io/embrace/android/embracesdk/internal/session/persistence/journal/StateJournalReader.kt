package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.session.persistence.MAX_PART_FILE_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.MAX_RECORD_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadOutcome.Absent
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadOutcome.Reason
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadOutcome.Unusable
import io.embrace.android.embracesdk.internal.session.persistence.journal.ProtoFrameReader.Read
import okio.ByteString
import okio.buffer
import okio.source
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Parses a part's journal, reading as far as the bytes allow.
 *
 * A truncated trailing record is expected after a kill and keeps everything before it. Complete records after the opening that are
 * unusable (undecodable, unknown frame types, non-increasing sequence) are skipped individually and reported each time the part is
 * read.
 */
class StateJournalReader(
    private val errorHandler: ErrorHandler,
    private val maxBytes: Long = MAX_PART_FILE_BYTES,
    private val maxRecordBytes: Long = MAX_RECORD_BYTES,
    private val openStream: (File) -> InputStream = ::FileInputStream,
) {

    private val codec = JournalCodec()

    fun read(file: File): JournalReadOutcome {
        val stream = try {
            openStream(file)
        } catch (exc: IOException) {
            // whatever the reason, an open that gives nothing to read is a journal that is missing
            return Absent
        }
        val size = file.length()
        return stream.source().buffer().use { source ->
            Parse(ProtoFrameReader(source), size, file).run()
        }
    }

    private inner class Parse(
        private val frames: ProtoFrameReader,
        private val fileSize: Long,
        private val file: File,
    ) {
        private val changes = ArrayList<JournalRecord.Change>()
        private val limits = ArrayList<JournalRecord.Limit>()
        private var close: JournalRecord.Close? = null
        private var stopped = false
        private var failed = false
        private var lastSeq = 0L

        fun run(): JournalReadOutcome {
            readVersion()?.let { return it }
            val opening = when (val first = readFirstRecord()) {
                is FirstRecord.Found -> first.opening
                is FirstRecord.NotFound -> return first.outcome
            }
            lastSeq = opening.seq
            while (readNext() == Next.CONTINUE) {
                // each record is kept or dropped as it is read
            }
            return JournalReadOutcome.Readable(
                ReadJournal(
                    opening = opening,
                    changes = changes,
                    limits = limits,
                    close = close,
                    showsStopped = stopped || failed,
                    failedPartWay = failed,
                ),
            )
        }

        private fun readVersion(): JournalReadOutcome? {
            val key = when (val read = frames.readKey()) {
                is Read.Key -> read
                else -> return versionKeyNotRead(read)
            }
            if (key.fieldNumber != JOURNAL_VERSION_FIELD || key.wireType != ProtoFrameReader.WIRE_TYPE_VARINT) {
                return Unusable(Reason.NO_VERSION)
            }
            return when (val version = frames.readVarint()) {
                is Read.Number -> if (version.value == JOURNAL_FORMAT_VERSION.toLong()) null else Unusable(Reason.UNSUPPORTED_VERSION)
                Read.Truncated -> Absent
                is Read.Failed -> Unusable(Reason.READ_FAILED)
                else -> Unusable(Reason.NO_VERSION)
            }
        }

        private fun versionKeyNotRead(read: Read): JournalReadOutcome = when (read) {
            Read.End -> Absent
            Read.Truncated -> if (startsVersionKey()) Absent else Unusable(Reason.NO_VERSION)
            is Read.Failed -> if (file.isDirectory) Absent else Unusable(Reason.READ_FAILED)
            else -> Unusable(Reason.NO_VERSION)
        }

        /**
         * True when the bytes before EOF are a valid prefix of some encoding of the version field's key. Such a file counts as
         * missing; any other short prefix is an unversioned journal.
         */
        private fun startsVersionKey(): Boolean {
            val bytes = try {
                openStream(file).use { it.readBytes() }
            } catch (exc: IOException) {
                return true
            }
            return bytes.isNotEmpty() &&
                (bytes[0].toInt() and VARINT_PAYLOAD) == VERSION_KEY &&
                bytes.drop(1).all { (it.toInt() and VARINT_PAYLOAD) == 0 }
        }

        private fun readFirstRecord(): FirstRecord {
            val start = frames.position
            val key = when (val read = frames.readKey()) {
                is Read.Key -> read
                Read.End -> return FirstRecord.NotFound(Absent)
                else -> return firstRecordNotRead(read)
            }
            if (!key.isRecordFrame()) {
                // a non-record frame in the opening's position counts as an undecodable opening
                return firstRecordNotRead(skipFrame(key))
            }
            val length = when (val read = frames.readVarint()) {
                is Read.Number -> read.value.takeIf { it >= 0 } ?: return firstRecordNotRead(Read.Unfindable)
                else -> return firstRecordNotRead(read)
            }
            // compared by subtraction, since a damaged length can be large enough to overflow a sum
            if (length > maxRecordBytes - (frames.position - start)) {
                return firstRecordNotRead(frames.skip(length))
            }
            val body = when (val read = frames.readBytes(length)) {
                is Read.Bytes -> read.value
                else -> return firstRecordNotRead(read)
            }
            return when (val record = decodeFirst(body)) {
                null -> FirstRecord.NotFound(Unusable(Reason.UNDECODABLE_FIRST_RECORD))
                is JournalRecord.Opening -> FirstRecord.Found(record)
                else -> FirstRecord.NotFound(Unusable(Reason.NOT_OPENING))
            }
        }

        /**
         * Maps a failed read of the opening frame: truncation means no journal, an I/O error means a failed read, anything else is an
         * undecodable opening.
         */
        private fun firstRecordNotRead(read: Read): FirstRecord = when (read) {
            Read.Truncated -> FirstRecord.NotFound(Absent)
            is Read.Failed -> FirstRecord.NotFound(Unusable(Reason.READ_FAILED))
            else -> {
                errorHandler.trackSdkError(SdkErrorType.StateJournalDecodeFail, IOException(UNDECODABLE_FIRST_MSG))
                FirstRecord.NotFound(Unusable(Reason.UNDECODABLE_FIRST_RECORD))
            }
        }

        private fun decodeFirst(body: ByteString): JournalRecord? = try {
            codec.decodeRecord(body)
        } catch (exc: Exception) {
            errorHandler.trackSdkError(SdkErrorType.StateJournalDecodeFail, exc)
            null
        }

        private fun readNext(): Next {
            val start = frames.position
            val key = when (val read = frames.readKey()) {
                is Read.Key -> read
                else -> return stopAt(read)
            }
            if (!key.isRecordFrame()) {
                return skipUnknownFrame(key)
            }
            val length = when (val read = frames.readVarint()) {
                is Read.Number -> read.value.takeIf { it >= 0 } ?: return stopAt(Read.Unfindable)
                else -> return stopAt(read)
            }
            // compared by subtraction, since a damaged length can be large enough to overflow a sum
            return when {
                // the file ends inside this record, as a process that died part way through an append leaves it
                length > fileSize - frames.position -> Next.STOP
                length > maxBytes - frames.position -> Next.STOP
                length > maxRecordBytes - (frames.position - start) -> skipOversizedRecord(length)
                else -> when (val read = frames.readBytes(length)) {
                    is Read.Bytes -> keep(read.value)
                    else -> stopAt(read)
                }
            }
        }

        /**
         * Maps the [read] outcome that ended the loop: EOF or a truncated frame end silently; an IO error marks the journal stopped;
         * an unfindable frame end also marks it stopped and is reported like a decode failure.
         */
        private fun stopAt(read: Read): Next {
            when (read) {
                is Read.Failed -> failed = true
                Read.Unfindable -> {
                    errorHandler.trackSdkError(SdkErrorType.StateJournalDecodeFail, IOException(UNFINDABLE_FRAME_MSG))
                    failed = true
                }
                else -> {}
            }
            return Next.STOP
        }

        private fun skipUnknownFrame(key: Read.Key): Next {
            val read = skipFrame(key)
            return when {
                read != Read.Skipped -> stopAt(read)
                frames.position > maxBytes -> Next.STOP
                else -> {
                    errorHandler.trackSdkError(SdkErrorType.StateJournalUnknownFrameFail, IOException(UNKNOWN_FRAME_MSG))
                    Next.CONTINUE
                }
            }
        }

        private fun skipOversizedRecord(length: Long): Next = when (val read = frames.skip(length)) {
            Read.Skipped -> {
                errorHandler.trackSdkError(SdkErrorType.StateJournalDecodeFail, IOException(OVERSIZED_RECORD_MSG))
                Next.CONTINUE
            }
            else -> stopAt(read)
        }

        private fun keep(body: ByteString): Next {
            val record = try {
                codec.decodeRecord(body)
            } catch (exc: Exception) {
                errorHandler.trackSdkError(SdkErrorType.StateJournalDecodeFail, exc)
                return Next.CONTINUE
            }
            when (record) {
                is JournalRecord.Opening ->
                    errorHandler.trackSdkError(SdkErrorType.StateJournalDecodeFail, IOException(SECOND_OPENING_MSG))
                is JournalRecord.Change -> keepChange(record)
                is JournalRecord.Limit -> limits.add(record)
                is JournalRecord.Close -> {
                    close = record
                    return Next.STOP
                }
                JournalRecord.Stop -> {
                    stopped = true
                    return Next.STOP
                }
            }
            return Next.CONTINUE
        }

        private fun keepChange(change: JournalRecord.Change) {
            if (change.seq > lastSeq) {
                changes.add(change)
                lastSeq = change.seq
            } else {
                errorHandler.trackSdkError(SdkErrorType.StateJournalOutOfOrderFail, IOException(OUT_OF_ORDER_MSG))
            }
        }

        /**
         * Skips a non-record frame using its wire type to find its length.
         */
        private fun skipFrame(key: Read.Key): Read = when (key.wireType) {
            ProtoFrameReader.WIRE_TYPE_VARINT -> when (val read = frames.readVarint()) {
                is Read.Number -> Read.Skipped
                else -> read
            }
            ProtoFrameReader.WIRE_TYPE_FIXED64 -> frames.skip(FIXED64_BYTES)
            ProtoFrameReader.WIRE_TYPE_FIXED32 -> frames.skip(FIXED32_BYTES)
            else -> when (val read = frames.readVarint()) {
                is Read.Number -> if (read.value < 0) Read.Unfindable else frames.skip(read.value)
                else -> read
            }
        }

        private fun Read.Key.isRecordFrame(): Boolean =
            fieldNumber == JOURNAL_RECORD_FIELD && wireType == ProtoFrameReader.WIRE_TYPE_LENGTH_DELIMITED
    }

    private enum class Next {
        CONTINUE,
        STOP,
    }

    private sealed class FirstRecord {
        class Found(val opening: JournalRecord.Opening) : FirstRecord()
        class NotFound(val outcome: JournalReadOutcome) : FirstRecord()
    }

    private companion object {
        const val FIXED64_BYTES = 8L
        const val FIXED32_BYTES = 4L
        const val VARINT_PAYLOAD = 0x7f
        const val VERSION_KEY = JOURNAL_VERSION_FIELD shl 3
        const val UNKNOWN_FRAME_MSG = "Unrecognized journal frame type"
        const val OVERSIZED_RECORD_MSG = "Journal record exceeds max record size"
        const val SECOND_OPENING_MSG = "Second opening record in journal"
        const val OUT_OF_ORDER_MSG = "Journal change out of order"
        const val UNFINDABLE_FRAME_MSG = "Journal frame whose end cannot be found"
        const val UNDECODABLE_FIRST_MSG = "First journal record does not decode"
    }
}
