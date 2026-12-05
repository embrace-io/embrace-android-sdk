package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.journal.JournalChangeData
import io.embrace.android.embracesdk.internal.state.journal.JournalCloseData
import io.embrace.android.embracesdk.internal.state.journal.JournalLimitData
import io.embrace.android.embracesdk.internal.state.journal.JournalOpenData
import io.embrace.android.embracesdk.internal.state.journal.JournalStateSummary
import okio.BufferedSource
import okio.ByteString
import java.io.IOException

/**
 * Reads a session part's `state_journal.pb` file using [ProtoFrameReader] and Wire protobuf adapters.
 */
class StateJournalReader(
    private val errorHandler: ErrorHandler,
    private val maxFileBytes: Long = MAX_PART_FILE_BYTES,
    private val maxRecordBytes: Long = MAX_RECORD_BYTES,
) {

    fun read(source: SessionPartSource): StateJournalReadResult {
        val stream = try {
            source.open(SessionPartFile.STATE_JOURNAL)
        } catch (_: IOException) {
            return StateJournalReadResult.Absent
        } ?: return StateJournalReadResult.Absent

        return stream.use(::readFromSource)
    }

    internal fun readFromSource(source: BufferedSource): StateJournalReadResult {
        val frameReader = ProtoFrameReader(
            source = source,
            maxFileBytes = maxFileBytes,
            maxRecordBytes = maxRecordBytes,
            includeFrameInLimits = true,
            skipOversizedRecords = true,
        )

        val versionCheck = readVersionHeader(frameReader)
        if (versionCheck != null) {
            return versionCheck
        }

        val open = when (val first = readFirstRecord(frameReader)) {
            is FirstRecordOutcome.Open -> first.data
            FirstRecordOutcome.Absent -> return StateJournalReadResult.Absent
            FirstRecordOutcome.Unusable -> return StateJournalReadResult.Unusable
        }

        return readRemainder(frameReader, open)
    }

    private fun readVersionHeader(frameReader: ProtoFrameReader): StateJournalReadResult? {
        return when (val versionFrame = frameReader.nextFrame(STATE_JOURNAL_RECORD_TAG)) {
            ProtoFrame.EndOfStream -> StateJournalReadResult.Absent
            is ProtoFrame.TornTail -> if (
                versionFrame.tornKeyValue == VERSION_FRAME_KEY ||
                versionFrame.tornVarintTag == STATE_JOURNAL_VERSION_TAG
            ) {
                StateJournalReadResult.Absent
            } else {
                StateJournalReadResult.Unusable
            }
            is ProtoFrame.Varint -> {
                val valid = versionFrame.tag == STATE_JOURNAL_VERSION_TAG &&
                    versionFrame.value == STATE_JOURNAL_FORMAT_VERSION.toLong()
                if (valid) null else StateJournalReadResult.Unusable
            }
            ProtoFrame.FileLimitReached,
            is ProtoFrame.LengthDelimited,
            is ProtoFrame.OversizedLengthDelimited,
            is ProtoFrame.Skipped,
            is ProtoFrame.Malformed,
            is ProtoFrame.ReadError,
            -> StateJournalReadResult.Unusable
        }
    }

    private fun readFirstRecord(frameReader: ProtoFrameReader): FirstRecordOutcome {
        return when (val firstFrame = frameReader.nextFrame(STATE_JOURNAL_RECORD_TAG)) {
            ProtoFrame.EndOfStream, is ProtoFrame.TornTail -> FirstRecordOutcome.Absent
            is ProtoFrame.ReadError, ProtoFrame.FileLimitReached -> FirstRecordOutcome.Unusable
            is ProtoFrame.Varint,
            is ProtoFrame.Skipped,
            is ProtoFrame.OversizedLengthDelimited,
            is ProtoFrame.Malformed,
            -> {
                errorHandler.trackSdkError(
                    SdkErrorType.StateJournalDecodeFail,
                    IllegalStateException("Unusable first frame in state journal: $firstFrame"),
                )
                FirstRecordOutcome.Unusable
            }
            is ProtoFrame.LengthDelimited -> {
                val record = decodeRecord(firstFrame.bytes) ?: return FirstRecordOutcome.Unusable
                val openProto = record.opening
                if (openProto == null) {
                    // First record is another known kind, not an opening record: counted as unread, not tracked.
                    FirstRecordOutcome.Unusable
                } else {
                    FirstRecordOutcome.Open(openProto.toDomain())
                }
            }
        }
    }

    private fun readRemainder(
        frameReader: ProtoFrameReader,
        open: JournalOpenData,
    ): StateJournalReadResult.Read {
        val acc = JournalAccumulator(open)
        var keepReading = true
        while (keepReading) {
            keepReading = processNextFrame(frameReader.nextFrame(STATE_JOURNAL_RECORD_TAG), acc)
        }
        return acc.buildResult()
    }

    private fun processNextFrame(frame: ProtoFrame, acc: JournalAccumulator): Boolean = when (frame) {
        ProtoFrame.EndOfStream,
        is ProtoFrame.TornTail,
        ProtoFrame.FileLimitReached,
        -> false

        is ProtoFrame.ReadError -> {
            acc.showsStopped = true
            acc.readErrorMidLaterRecord = true
            false
        }

        is ProtoFrame.Malformed -> {
            errorHandler.trackSdkError(SdkErrorType.StateJournalDecodeFail, IOException(frame.reason))
            acc.showsStopped = true
            acc.readErrorMidLaterRecord = true
            false
        }

        is ProtoFrame.Varint, is ProtoFrame.Skipped -> {
            errorHandler.trackSdkError(
                SdkErrorType.StateJournalUnknownFrameFail,
                IllegalStateException("Unknown frame in state journal: $frame"),
            )
            true
        }

        is ProtoFrame.OversizedLengthDelimited -> {
            errorHandler.trackSdkError(
                SdkErrorType.StateJournalDecodeFail,
                IllegalStateException("State journal record exceeded size limit: ${frame.frameBytes} bytes"),
            )
            true
        }

        is ProtoFrame.LengthDelimited -> processRecordBytes(frame.bytes, acc)
    }

    private fun processRecordBytes(bytes: ByteString, acc: JournalAccumulator): Boolean {
        val record = decodeRecord(bytes) ?: return true
        return when {
            record.opening != null -> {
                errorHandler.trackSdkError(
                    SdkErrorType.StateJournalDecodeFail,
                    IllegalStateException("Unexpected second opening record in state journal"),
                )
                true
            }
            record.change != null -> {
                applyChange(record.change.toDomain(), acc)
                true
            }
            record.limit != null -> {
                val limit = record.limit.toDomain()
                acc.highestSeq = maxOf(acc.highestSeq, limit.seq)
                acc.limits.add(limit)
                true
            }
            record.close != null -> {
                val closeData = record.close.toDomain()
                acc.highestSeq = maxOf(acc.highestSeq, closeData.lastSeq)
                acc.close = closeData
                false
            }
            record.stop != null -> {
                acc.showsStopped = true
                false
            }
            else -> true
        }
    }

    private fun applyChange(change: JournalChangeData, acc: JournalAccumulator) {
        if (change.seq <= acc.lastKeptSeq) {
            errorHandler.trackSdkError(
                SdkErrorType.StateJournalOutOfOrderFail,
                IllegalStateException("Out-of-order state change seq ${change.seq} after ${acc.lastKeptSeq}"),
            )
            return
        }
        acc.lastKeptSeq = change.seq
        acc.highestSeq = maxOf(acc.highestSeq, change.seq)
        acc.changes.add(change)
        acc.latestByName[change.stateName] = StateEntry(
            name = change.stateName,
            value = change.newValue,
            isSystem = change.isSystem,
        )
    }

    private fun decodeRecord(bytes: ByteString): StateJournalRecord? {
        val record = try {
            StateJournalRecord.ADAPTER.decode(bytes)
        } catch (exc: Exception) {
            errorHandler.trackSdkError(SdkErrorType.StateJournalDecodeFail, exc)
            return null
        }
        val kindCount = countSetKinds(record)
        if (kindCount != 1) {
            errorHandler.trackSdkError(
                SdkErrorType.StateJournalDecodeFail,
                IllegalStateException("State journal record had $kindCount known kinds"),
            )
            return null
        }
        return record
    }

    private fun countSetKinds(record: StateJournalRecord): Int {
        var count = 0
        if (record.opening != null) {
            count++
        }
        if (record.change != null) {
            count++
        }
        if (record.limit != null) {
            count++
        }
        if (record.close != null) {
            count++
        }
        if (record.stop != null) {
            count++
        }
        return count
    }

    private fun StateJournalOpen.toDomain(): JournalOpenData = JournalOpenData(
        processIdentifier = process_identifier,
        initialSeq = initial_seq,
        partStartTimeMs = part_start_time_ms,
        initialValues = initial_values.map {
            StateEntry(name = it.name, value = it.state_value, isSystem = it.is_system)
        },
        notInSessionCounts = buildMap(not_in_session_counts.size) {
            not_in_session_counts.forEach { entry ->
                if (entry.count > 0) {
                    put(entry.name, entry.count)
                }
            }
        },
    )

    private fun StateJournalChange.toDomain(): JournalChangeData = JournalChangeData(
        seq = seq,
        timestampMs = timestamp_ms,
        stateName = state_name,
        newValue = new_value,
        isSystem = is_system,
        attributes = buildMap(attributes.size) {
            attributes.forEach { put(it.key, it.attr_value) }
        },
    )

    private fun StateJournalLimit.toDomain(): JournalLimitData = JournalLimitData(
        stateName = state_name.takeIf { it.isNotEmpty() },
        limitValue = limit_value,
        seq = seq,
        timestampMs = timestamp_ms,
    )

    private fun StateJournalClose.toDomain(): JournalCloseData = JournalCloseData(
        lastSeq = last_seq,
        totalRefused = total_refused,
        globalLimit = if (has_global_limit) global_limit else null,
        stateSummaries = state_summaries.map { entry ->
            JournalStateSummary(
                name = entry.name,
                refusedCount = entry.refused_count,
                reportedDropCount = entry.reported_drop_count,
                stateLimit = if (entry.has_state_limit) entry.state_limit else null,
                finalValue = if (entry.has_final_value) entry.final_value else null,
                finalIsSystem = entry.final_is_system,
                finalSeq = if (entry.has_final_value) entry.final_seq else null,
            )
        },
    )

    private class JournalAccumulator(val open: JournalOpenData) {
        val changes = mutableListOf<JournalChangeData>()
        val limits = mutableListOf<JournalLimitData>()
        val latestByName = LinkedHashMap<String, StateEntry>().apply {
            open.initialValues.forEach { put(it.name, it) }
        }
        var lastKeptSeq: Long = open.initialSeq
        var highestSeq: Long = open.initialSeq
        var close: JournalCloseData? = null
        var showsStopped: Boolean = false
        var readErrorMidLaterRecord: Boolean = false

        fun buildResult(): StateJournalReadResult.Read {
            val globalLimitReached = limits.any { it.stateName == null }
            val staleStates = when {
                showsStopped || globalLimitReached -> latestByName.keys.toSet()
                else -> limits.mapNotNull { it.stateName }.filterTo(LinkedHashSet()) { it in latestByName }
            }
            val journal = DecodedStateJournal(
                open = open,
                changes = changes,
                limits = limits,
                close = close,
                showsStopped = showsStopped,
                highestSeq = highestSeq,
                latestValues = latestByName.values.toList(),
                staleStates = staleStates,
            )
            return StateJournalReadResult.Read(
                journal = journal,
                readErrorMidLaterRecord = readErrorMidLaterRecord,
            )
        }
    }

    private sealed class FirstRecordOutcome {
        data class Open(val data: JournalOpenData) : FirstRecordOutcome()
        object Absent : FirstRecordOutcome()
        object Unusable : FirstRecordOutcome()
    }

    private companion object {
        private const val VERSION_FRAME_KEY: Long =
            ((STATE_JOURNAL_VERSION_TAG shl 3) or ProtoFrameReader.WIRE_TYPE_VARINT).toLong()
    }
}
