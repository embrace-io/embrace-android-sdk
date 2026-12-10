package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.session.persistence.FileSessionPartSource
import io.embrace.android.embracesdk.internal.session.persistence.STATE_JOURNAL_FILE_NAME
import io.embrace.android.embracesdk.internal.state.journal.StateCountEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateTally
import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.internal.state.snapshot.DeadProcessStamp
import io.embrace.android.embracesdk.internal.utils.FileWriteCounters
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.io.File

internal const val JOURNAL_PROCESS_ID = "0123456789abcdef"
internal const val JOURNAL_PART_START_MS = 1_700_000_000_000L

internal fun journalFile(partDir: File): File = File(partDir, STATE_JOURNAL_FILE_NAME)

internal fun partSource(partDir: File) = FileSessionPartSource(partDir)

/**
 * A writer over a real file in [partDir], whose worker runs each task as it is submitted unless [worker] says otherwise.
 */
internal fun journalWriter(
    partDir: File,
    telemetry: FakeInternalTelemetryService = FakeInternalTelemetryService(),
    errorHandler: FakeErrorHandler = FakeErrorHandler(throwOnSdkError = false),
    worker: BackgroundWorker = BackgroundWorker(BlockingScheduledExecutorService(blockingMode = false)),
    maxBytes: Long = 12L * 1024 * 1024,
    maxRecordBytes: Long = 1024L * 1024,
    fileSource: () -> StateJournalFile? = {
        AppendOnlyStateJournalFile(journalFile(partDir), FileWriteCounters("bytes", "files"))
    },
) = StateJournalWriter(worker, telemetry, errorHandler, maxBytes, maxRecordBytes, fileSource)

internal fun value(text: String, generated: Boolean = false): StateValue = StateValue.of(text, generated)

internal fun opening(
    sequence: Long = 0,
    values: Map<String, StateValue> = emptyMap(),
    notInSession: List<StateCountEntry> = emptyList(),
    processIdentifier: String = JOURNAL_PROCESS_ID,
) = StateJournalRecord.Opening(
    processIdentifier = processIdentifier,
    snapshot = DeadProcessStamp.of(sequence, values, emptySet()).snapshot,
    partStartMs = JOURNAL_PART_START_MS,
    notInSessionCounts = notInSession,
)

internal fun change(
    sequence: Long,
    name: String = "network",
    text: String = "wifi",
    generated: Boolean = false,
    timestampMs: Long = JOURNAL_PART_START_MS + sequence,
    attributes: Map<String, String> = emptyMap(),
) = StateJournalRecord.Change(sequence, timestampMs, name, value(text, generated), attributes)

internal fun limit(name: String?, limit: Int, sequence: Long) =
    StateJournalRecord.Limit(name, limit, sequence, JOURNAL_PART_START_MS + sequence)

internal fun close(
    lastSequence: Long,
    refusedChanges: Int = 0,
    globalLimit: Int? = null,
    tallies: List<StateTally> = emptyList(),
) = StateJournalRecord.Close(lastSequence, refusedChanges, globalLimit, tallies)
