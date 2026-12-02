package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import java.io.File
import java.io.FileOutputStream

internal const val STATE_JOURNAL_FILE_NAME = "state_journal.pb"

/**
 * Value of `format_version` in the first frame of a state journal file.
 */
const val STATE_JOURNAL_FORMAT_VERSION: Int = 1

/** The frame a journal opens with, stamping the layout its entries are written in. */
internal val STATE_JOURNAL_HEADER: ByteArray =
    StateJournalFile.ADAPTER.encode(StateJournalFile(format_version = STATE_JOURNAL_FORMAT_VERSION))

/** The frame that marks a journal whose writing ended early. */
internal val STATE_JOURNAL_STOP_FRAME: ByteArray = frameOf(StateJournalEntry(stop = StateJournalStop()))

internal fun frameOf(entry: StateJournalEntry): ByteArray =
    StateJournalFile.ADAPTER.encode(StateJournalFile(entries = listOf(entry)))

/**
 * The bytes a journal is kept in. Split out from the writer so that a test can make a write fail part way through.
 */
interface StateJournalStorage : AutoCloseable {

    /**
     * Adds [bytes] to the end. A failure may leave some of them written.
     */
    fun append(bytes: ByteArray)

    /**
     * Cuts everything after the first [size] bytes.
     */
    fun truncate(size: Long)
}

/**
 * File-backed storage opened in append mode. Writes are unbuffered in this process: once [append] returns the bytes are with
 * the OS, and nothing is lost if the process is killed. No fsync is issued.
 */
class FileStateJournalStorage(private val file: File) : StateJournalStorage {

    private var stream: FileOutputStream? = null

    override fun append(bytes: ByteArray) {
        val out = stream ?: FileOutputStream(file, true).also { stream = it }
        out.write(bytes)
    }

    override fun truncate(size: Long) {
        val out = stream ?: FileOutputStream(file, true).also { stream = it }
        out.channel.truncate(size)
    }

    override fun close() {
        stream?.close()
        stream = null
    }
}

/**
 * Opens the writer for the state journal of the session part [target] writes to, or returns null if that part has no
 * directory on disk. A write that fails is reported to [onFailure]. A missing directory is not: the part's other writers
 * report it, under the error they report it with when there is no journal.
 */
fun openStateJournalWriter(target: SessionPartWriteTarget, onFailure: (Throwable) -> Unit): StateJournalWriter? {
    val directory = target.directory ?: return null
    val partDir = target.partDirIfPresent(directory) ?: return null
    return StateJournalWriter(
        storage = FileStateJournalStorage(File(partDir, STATE_JOURNAL_FILE_NAME)),
        onWrite = target.counters::recordWrite,
        onFailure = onFailure,
    )
}

/**
 * Encodes [StateJournalRecord]s as frames and appends them to [storage]. Not thread-safe.
 *
 * After the first failed append the writer is closed for good: [append] returns false from then on, even for a record that
 * would fit. That keeps the file a gap-free prefix of what was offered. A stop frame is added when the file still takes one.
 */
class StateJournalWriter(
    private val storage: StateJournalStorage,
    private val maxBytes: Long = MAX_PART_FILE_BYTES,
    private val maxRecordBytes: Long = MAX_RECORD_BYTES,
    private val onWrite: (bytes: Long) -> Unit = {},
    private val onFailure: (Throwable) -> Unit = {},
) : AutoCloseable {

    private var size = 0L
    private var started = false

    /**
     * Whether a record could not be appended, after which nothing more is.
     */
    var stopped: Boolean = false
        private set

    /**
     * Appends [record] and returns whether it is now in the file.
     */
    fun append(record: StateJournalRecord): Boolean {
        if (stopped) {
            return false
        }
        val entry = try {
            record.toEntry()
        } catch (failure: Throwable) {
            onFailure(failure)
            stop(mark = started)
            return false
        }
        val written = if (started) appendEntry(entry) else appendOpening(record, entry)
        if (written && record is StateJournalRecord.Close) {
            close()
        }
        return written
    }

    override fun close() {
        try {
            storage.close()
        } catch (failure: Throwable) {
            onFailure(failure)
        }
    }

    private fun appendOpening(record: StateJournalRecord, entry: StateJournalEntry): Boolean {
        if (record !is StateJournalRecord.Open || StateJournalEntry.ADAPTER.encodedSize(entry) > maxRecordBytes) {
            stop(mark = false)
            return false
        }
        val bytes = STATE_JOURNAL_HEADER + frameOf(entry)
        return try {
            storage.append(bytes)
            size = bytes.size.toLong()
            started = true
            onWrite(size)
            true
        } catch (failure: Throwable) {
            onFailure(failure)
            try {
                storage.truncate(0)
            } catch (_: Throwable) {
                // what is left is shorter than one whole record, which reads as no journal at all
            }
            stop(mark = false)
            false
        }
    }

    private fun appendEntry(entry: StateJournalEntry): Boolean {
        val frame = frameOf(entry)
        val tooLarge = StateJournalEntry.ADAPTER.encodedSize(entry) > maxRecordBytes
        if (tooLarge || size + frame.size > maxBytes - STATE_JOURNAL_STOP_FRAME.size) {
            stop(mark = true)
            return false
        }
        return try {
            storage.append(frame)
            size += frame.size
            onWrite(frame.size.toLong())
            true
        } catch (failure: Throwable) {
            onFailure(failure)
            val cut = try {
                storage.truncate(size)
                true
            } catch (_: Throwable) {
                false
            }
            stop(mark = cut)
            false
        }
    }

    private fun stop(mark: Boolean) {
        stopped = true
        if (mark) {
            try {
                storage.append(STATE_JOURNAL_STOP_FRAME)
                size += STATE_JOURNAL_STOP_FRAME.size
            } catch (_: Throwable) {
                // the file then ends as one cut off by the process dying would
            }
        }
        close()
    }
}

internal fun StateJournalRecord.toEntry(): StateJournalEntry = when (this) {
    is StateJournalRecord.Open -> StateJournalEntry(
        part_open = StateJournalOpen(
            sequence = sequence,
            part_start_ms = partStartMs,
            values = List(snapshot.size) { i ->
                val value = snapshot.valueAt(i)
                StateJournalStateValue(name = snapshot.nameAt(i), text = value.text, generated = value.generated)
            },
            not_in_session = notInSessionCounts.map { StateJournalCount(name = it.name, count = it.count) },
        ),
    )

    is StateJournalRecord.Change -> StateJournalEntry(
        change = StateJournalChange(
            sequence = sequence,
            timestamp_ms = timestampMs,
            name = name,
            text = value.text,
            generated = value.generated,
            attributes = attributes.map { StateJournalAttribute(key = it.key, text = it.value) },
        ),
    )

    is StateJournalRecord.LimitReached -> StateJournalEntry(
        limit_reached = StateJournalLimit(name = name, limit = limit, sequence = sequence, timestamp_ms = timestampMs),
    )

    is StateJournalRecord.Close -> StateJournalEntry(
        part_close = StateJournalClose(
            last_sequence = lastSequence,
            refused_changes = refusedChanges,
            global_limit = globalLimit,
            states = states.map {
                StateJournalCloseState(
                    name = it.name,
                    refused_changes = it.refusedChanges,
                    reported_drops = it.reportedDrops,
                    limit = it.limit,
                    final_text = it.finalValue?.text,
                    final_generated = it.finalValue?.generated == true,
                    final_sequence = it.finalSequence,
                )
            },
        ),
    )

    is StateJournalRecord.Stop -> StateJournalEntry(stop = StateJournalStop())
}
