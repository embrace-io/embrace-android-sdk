package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.session.persistence.MAX_PART_FILE_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.MAX_RECORD_BYTES
import io.embrace.android.embracesdk.internal.session.persistence.ProtoFrameReader
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import okio.BufferedSource
import java.io.IOException
import java.net.ProtocolException

/**
 * Turns a journal file into [StateJournalRead], keeping the prefix of usable records.
 *
 * A torn tail is expected after a kill and is silent. Complete but corrupt bytes go to [onUndecodable] each time they
 * are read. Corruption, a sequence that fails to increase and a read that fails after the opening all end the prefix and
 * set [StateJournalContents.showsStop].
 */
internal class StateJournalReader(
    private val onUndecodable: (Throwable) -> Unit,
    private val maxBytes: Long = MAX_PART_FILE_BYTES,
    private val maxRecordBytes: Long = MAX_RECORD_BYTES,
) {

    fun read(source: BufferedSource): StateJournalRead {
        val frames = ProtoFrameReader(source, maxBytes, maxRecordBytes)
        val versionTag = frames.nextTag() ?: return endedBeforeRecords(frames)
        if (versionTag != StateJournalFormat.VERSION_TAG || frames.isLengthDelimited()) {
            return StateJournalRead.Unread
        }
        val version = frames.readVarint32() ?: return endedBeforeRecords(frames)
        if (version != StateJournalFormat.VERSION) {
            return StateJournalRead.Unread
        }
        val opening = when (val first = nextRecord(frames)) {
            Frame.End, Frame.FileLimit -> return StateJournalRead.Absent
            Frame.ReadFailed -> return StateJournalRead.Unread
            is Frame.Undecodable -> {
                onUndecodable(first.cause)
                return StateJournalRead.Unread
            }
            is Frame.Decoded -> first.record.opening?.toRecord() ?: return firstRecordNotOpening(first.record)
        }
        return StateJournalRead.Read(readAfterOpening(frames, opening))
    }

    private fun readAfterOpening(frames: ProtoFrameReader, opening: StateJournalRecord.Opening): StateJournalContents {
        val changes = mutableListOf<StateJournalRecord.Change>()
        val limits = mutableListOf<StateJournalRecord.Limit>()
        var close: StateJournalRecord.Close? = null
        var showsStop = false
        var readFailed = false
        var lastSeq = opening.seq
        var reading = true
        while (reading) {
            when (val frame = nextRecord(frames)) {
                Frame.End, Frame.FileLimit -> reading = false
                Frame.ReadFailed -> {
                    // what follows is unknown, so the journal is taken to have stopped, and nothing is tracked for it
                    readFailed = true
                    showsStop = true
                    reading = false
                }
                is Frame.Undecodable -> {
                    onUndecodable(frame.cause)
                    showsStop = true
                    reading = false
                }
                is Frame.Decoded -> {
                    val record = frame.record
                    val change = record.change
                    when {
                        change != null && change.seq <= lastSeq -> {
                            showsStop = true
                            reading = false
                        }
                        change != null -> {
                            changes.add(change.toRecord())
                            lastSeq = change.seq
                        }
                        record.limit != null -> limits.add(record.limit.toRecord())
                        record.close != null -> {
                            close = record.close.toRecord()
                            reading = false
                        }
                        record.stop != null -> {
                            showsStop = true
                            reading = false
                        }
                        else -> {
                            // a second opening is as much a fault as a record of no known kind
                            onUndecodable(IOException(UNKNOWN_RECORD_MSG))
                            showsStop = true
                            reading = false
                        }
                    }
                }
            }
        }
        return StateJournalContents(opening, changes, limits, close, showsStop, readFailed)
    }

    private fun firstRecordNotOpening(record: StateJournalRecordProto): StateJournalRead {
        val knownKind = record.change != null || record.limit != null || record.stop != null || record.close != null
        if (!knownKind) {
            onUndecodable(IOException(UNKNOWN_RECORD_MSG))
        }
        return StateJournalRead.Unread
    }

    private fun endedBeforeRecords(frames: ProtoFrameReader): StateJournalRead = when (frames.corruption) {
        null -> StateJournalRead.Absent
        else -> StateJournalRead.Unread
    }

    private fun nextRecord(frames: ProtoFrameReader): Frame {
        val tag = frames.nextTag() ?: return frames.endFrame()
        if (tag != StateJournalFormat.RECORD_TAG || !frames.isLengthDelimited()) {
            return Frame.Undecodable(IOException(UNKNOWN_FRAME_MSG))
        }
        val declared = frames.declaredLength
        if (declared > maxRecordBytes) {
            return Frame.Undecodable(IOException(OVERSIZED_RECORD_MSG))
        }
        if (declared < 0) {
            // the length itself was cut short
            return Frame.End
        }
        val bytes = frames.readRecord() ?: return frames.endFrame()
        return try {
            Frame.Decoded(StateJournalRecordProto.ADAPTER.decode(bytes))
        } catch (exc: Exception) {
            Frame.Undecodable(exc)
        }
    }

    private fun ProtoFrameReader.endFrame(): Frame {
        val fault = corruption
        return when {
            // the protobuf reader's own fault is framing it cannot follow, which is a record that does not decode, not a read
            fault is ProtocolException -> Frame.Undecodable(fault)
            fault != null -> Frame.ReadFailed
            stoppedAtLimit -> Frame.FileLimit
            else -> Frame.End
        }
    }

    private sealed class Frame {
        object End : Frame()
        object FileLimit : Frame()
        object ReadFailed : Frame()
        class Undecodable(val cause: Throwable) : Frame()
        class Decoded(val record: StateJournalRecordProto) : Frame()
    }

    private companion object {
        const val UNKNOWN_FRAME_MSG = "State journal frame of an unknown kind"
        const val UNKNOWN_RECORD_MSG = "State journal record of an unknown kind"
        const val OVERSIZED_RECORD_MSG = "State journal record exceeds the maximum size"
    }
}
