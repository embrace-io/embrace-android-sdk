package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.fakes.FakeAttributesMutator
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.fakeBackgroundWorker
import io.embrace.android.embracesdk.internal.otel.state.StateReplay
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.capture.StateDeclaration
import io.embrace.android.embracesdk.internal.state.capture.StateUpdate
import io.embrace.android.embracesdk.internal.state.recorder.StateRecorderImpl
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * A change's path from a reporter through the recorder, the journal's writer and the replay, with the real parts of each.
 */
internal class StateReplayPathTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var logger: RecordingLogger
    private lateinit var replayThread: ScheduledExecutorService
    private val network = StateDeclaration("network", 100, emptyList())

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("sessions")
        assertTrue(File(sessionsDir, PART.dirName).mkdirs())
        clock = FakeClock(START_MS)
        telemetryService = FakeInternalTelemetryService()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        logger = RecordingLogger()
        replayThread = Executors.newSingleThreadScheduledExecutor()
    }

    @After
    fun tearDown() {
        replayThread.shutdownNow()
    }

    @Test
    fun `a reporter does not wait while the replay's worker is held in an app's processor`() {
        val recorder = recorder(replay(BackgroundWorker(replayThread)))
        recorder.switchJournal(writer(fakeBackgroundWorker()), START_MS)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        logger.onEmit = {
            entered.countDown()
            release.await(WAIT_SECONDS, TimeUnit.SECONDS)
        }
        report(recorder, "wifi")
        assertTrue(entered.await(WAIT_SECONDS, TimeUnit.SECONDS))

        val reported = CountDownLatch(1)
        Thread {
            report(recorder, "none")
            reported.countDown()
        }.start()
        val reportedWhileHeld = reported.await(WAIT_SECONDS, TimeUnit.SECONDS)
        release.countDown()
        awaitReplay()

        assertTrue(reportedWhileHeld)
        assertEquals(listOf(1L, 2L), logger.changeSequenceNumbers())
    }

    @Test
    fun `a change a drain under way appends as the drain asked for is refused still has its event`() {
        val recorder = recorder(replay(BackgroundWorker(replayThread)))
        // the first drain runs; the second is run as if by a drain already under way, and then refused as a shut-down pool refuses
        recorder.switchJournal(writer(BackgroundWorker(RunThenRefuseExecutor(refuseFromSubmit = 2))), START_MS)

        report(recorder, "wifi")
        report(recorder, "none")
        awaitReplay()

        assertTrue(File(File(sessionsDir, PART.dirName), JOURNAL_FILE_NAME).length() > 0)
        assertEquals(listOf(1L), logger.changeSequenceNumbers())
    }

    private fun recorder(replay: StateReplay) = StateRecorderImpl(clock, telemetryService, replay, {
        PROCESS_IDENTIFIER
    }).apply {
        onDeclaration(network)
    }

    private fun replay(worker: BackgroundWorker) = StateReplay(
        loggerProvider = { logger },
        worker = worker,
        processIdentifierProvider = { PROCESS_IDENTIFIER },
        verbose = false,
        telemetryService = telemetryService,
        errorHandler = errorHandler,
    )

    private fun writer(worker: BackgroundWorker) = StateJournalWriter(
        SessionPartWriteTarget(lazy { sessionsDir }, clock) { PART },
        worker,
        errorHandler,
        telemetryService,
    )

    private fun report(recorder: StateRecorderImpl, value: String) {
        recorder.onUpdate(StateUpdate(network, value, false, clock.tick(1), emptyMap(), 0))
    }

    private fun awaitReplay() {
        replayThread.submit {}.get(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    /**
     * Runs every task it is handed on the calling thread. From the [refuseFromSubmit]th on it then returns a future that is
     * already cancelled, which is how the SDK's pool rejects work after shutdown.
     */
    private class RunThenRefuseExecutor(private val refuseFromSubmit: Int) : ScheduledThreadPoolExecutor(1) {
        private var submits = 0

        override fun submit(task: Runnable): Future<*> {
            submits++
            task.run()
            return if (submits >= refuseFromSubmit) {
                FutureTask(task, Unit).apply { cancel(false) }
            } else {
                CompletableFuture.completedFuture(Unit)
            }
        }
    }

    private class RecordingLogger : Logger {
        private val events = CopyOnWriteArrayList<Map<String, Any>>()

        @Volatile
        var onEmit: () -> Unit = {}

        fun changeSequenceNumbers(): List<Long> = events
            .filter { it[StateAttributeKeys.NAME] != null }
            .map { it[StateAttributeKeys.SEQ] as Long }

        override fun enabled(context: Context?, severityNumber: SeverityNumber?, eventName: String?): Boolean = true

        override fun emit(
            body: Any?,
            eventName: String?,
            timestamp: Long,
            observedTimestamp: Long,
            context: Context?,
            severityNumber: SeverityNumber?,
            severityText: String?,
            exception: Throwable?,
            attributes: (AttributesMutator.() -> Unit)?,
        ) {
            onEmit()
            val container = FakeAttributesMutator()
            attributes?.invoke(container)
            events.add(container.attributes)
        }
    }

    private companion object {
        const val START_MS = 1_700_000_000_000L
        const val WAIT_SECONDS = 10L
        const val PROCESS_IDENTIFIER = "a1b2c3d4e5f60718"
        const val JOURNAL_FILE_NAME = "state_journal.pb"

        val PART = SessionPartDirectory(
            timestamp = START_MS,
            uuid = "2c7f3b10-5a4e-4b8f-9d61-0e3a5c7b9d21",
            userSessionId = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee",
            sessionPartId = "ffffffffffffffffffffffffffffffff",
        )
    }
}
