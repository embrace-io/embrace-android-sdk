package io.embrace.android.embracesdk.internal.state.recorder

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadOutcome
import io.embrace.android.embracesdk.internal.session.persistence.journal.ReadJournal
import io.embrace.android.embracesdk.internal.session.persistence.journal.STATE_JOURNAL_FILE_NAME
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalReader
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalWriter
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.io.File

/**
 * Makes real journals in session part folders under [sessionsDir], appended on a worker that runs each task as it is submitted.
 */
internal class JournalFixture(
    private val sessionsDir: File,
    val errorHandler: FakeErrorHandler = FakeErrorHandler(throwOnSdkError = false),
    val executor: BlockingScheduledExecutorService = BlockingScheduledExecutorService(blockingMode = false),
) {
    var stops: Int = 0
        private set

    private var parts = 0

    fun newJournal(worker: BackgroundWorker = BackgroundWorker(executor)): Pair<StateJournalWriter, File> {
        parts++
        val directory = SessionPartDirectory(
            timestamp = 1_700_000_000_000L + parts,
            uuid = "c2610cd1-389f-422a-bfbc-25312c7a59${parts.toString().padStart(2, '0')}",
            userSessionId = "A".repeat(32),
            sessionPartId = parts.toString().padStart(32, '0'),
        )
        val partDir = File(sessionsDir, directory.dirName).apply { mkdirs() }
        val writer = StateJournalWriter(
            target = SessionPartWriteTarget(lazy { sessionsDir }, FakeClock()) { directory },
            directory = directory,
            worker = worker,
            errorHandler = errorHandler,
            onStopped = { stops++ },
        )
        return writer to File(partDir, STATE_JOURNAL_FILE_NAME)
    }

    fun read(file: File): JournalReadOutcome = StateJournalReader(errorHandler).read(file)

    fun readable(file: File): ReadJournal = (read(file) as JournalReadOutcome.Readable).journal
}
