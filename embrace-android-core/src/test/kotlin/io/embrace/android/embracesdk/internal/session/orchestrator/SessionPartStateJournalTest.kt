package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeEnvelopeMetadataSource
import io.embrace.android.embracesdk.fakes.FakeEnvelopeResourceSource
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.capture.state.StateEventRelay
import io.embrace.android.embracesdk.internal.capture.state.StateRecorder
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.injection.WorkerThreadPoolImpl
import io.embrace.android.embracesdk.internal.otel.state.StateEventSink
import io.embrace.android.embracesdk.internal.session.persistence.QueuedStateJournalSink
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalEntryProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateJournalProgress
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.Worker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * How the writer of session part files keeps the state journal of each part: when it is begun and ended, and that nothing of
 * it is written anywhere but on the worker.
 */
internal class SessionPartStateJournalTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var recorder: StateRecorder
    private lateinit var currentSessionPartSpan: FakeCurrentSessionPartSpan
    private val state = StateDeclaration("screen", 100)

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("parts")
        clock = FakeClock()
        executor = BlockingScheduledExecutorService(clock, true)
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        telemetryService = FakeInternalTelemetryService()
        recorder = StateRecorder(clock, telemetryService).apply { onDeclaration(state) }
        val sessionSpan = FakeEmbraceSdkSpan(name = "session", type = EmbType.Ux.Session).apply { start(clock.now()) }
        currentSessionPartSpan = FakeCurrentSessionPartSpan(clock).apply { sessionPartSpan = sessionSpan }
    }

    @Test
    fun `a journal begins with its part and reaches the disk only when the worker runs`() {
        val writer = createWriter()
        report("before any part")
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART)
        report("in the part")

        assertEquals(emptyList<String>(), sessionsDir.list().orEmpty().toList())
        executor.drainWrites()
        assertEquals(listOf("opening:before any part", "change:in the part"), journalOf(FIRST_PART))
    }

    @Test
    fun `the step that begins the next part's journal ends the one before, which is sealed only after that`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART)
        report("a")
        writer.onSessionPartEnded(FIRST_PART)

        // the ended part is still the one a change is listed in, until the next one's journal begins
        report("as the part changes")
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SECOND_PART)
        writer.onSessionPartChangeComplete()
        report("b")
        executor.drainWrites()

        assertEquals(listOf("opening:", "change:a", "change:as the part changes", "close"), journalOf(FIRST_PART))
        assertEquals(listOf("opening:as the part changes", "change:b"), journalOf(SECOND_PART))
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    @Test
    fun `the journal of a part that nothing follows is ended when the transition completes`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART)
        report("a")
        writer.onSessionPartEnded(FIRST_PART)
        report("as the part ends")
        writer.onSessionPartChangeComplete()
        report("with no part")
        executor.drainWrites()

        assertEquals(listOf("opening:", "change:a", "change:as the part ends", "close"), journalOf(FIRST_PART))

        // what changed with no part in progress is only counted, as the next part's journal begins
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SECOND_PART)
        executor.drainWrites()
        assertEquals(listOf("opening:with no part"), journalOf(SECOND_PART))
        assertEquals(1, entriesOf(SECOND_PART).single().opening?.not_in_session_counts?.single()?.count)
    }

    @Test
    fun `a part whose end was missed has its journal ended before its files are sealed`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART)
        report("a")
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SECOND_PART)
        report("b")
        executor.drainWrites()

        assertEquals(listOf("opening:", "change:a", "close"), journalOf(FIRST_PART))
        assertEquals(listOf("opening:a", "change:b"), journalOf(SECOND_PART))
        assertEquals(1, errorHandler.sdkErrorMessages.size)
    }

    @Test
    fun `no journal file is made where nothing records state`() {
        val writer = createWriter(stateRecorder = null)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART)
        assertEquals(emptyList<String>(), journalObjectsHeldFor(writer))
        writer.onSessionPartEnded(FIRST_PART)
        writer.onSessionPartChangeComplete()
        executor.drainWrites()

        assertFalse(journalFile(FIRST_PART).exists())

        // where state is recorded the same look finds the journal's writer, its queue and its progress
        val recording = createWriter()
        recording.onSessionPartStarted(clock.now(), USER_SESSION_ID, SECOND_PART)
        assertEquals(3, journalObjectsHeldFor(recording).size)
    }

    /**
     * The journal objects the writers of the part in progress hold, by class name, found by looking at their fields.
     */
    private fun journalObjectsHeldFor(writer: SessionPartWriterImpl): List<String> {
        val current = SessionPartWriterImpl::class.java.getDeclaredField("current").apply { isAccessible = true }.get(writer)
        val found = ArrayList<String>()
        fun look(holder: Any?, depth: Int) {
            if (holder == null) {
                return
            }
            for (field in holder.javaClass.declaredFields) {
                field.isAccessible = true
                val value = (field.get(holder) as? Lazy<*>)?.takeIf { it.isInitialized() }?.value ?: field.get(holder)
                when (value) {
                    is StateJournalWriter, is QueuedStateJournalSink, is StateJournalProgress -> found.add(value.javaClass.simpleName)
                    else -> if (depth > 0 && value != null && value.javaClass.name.contains("PartStateJournal")) {
                        look(value, depth - 1)
                    }
                }
            }
        }
        look(current, 1)
        return found.distinct()
    }

    @Test
    fun `a change reported once the worker has shut down stops the journal and is counted once`() {
        // the SDK's own worker, once shut down, refuses work by handing the task back cancelled. Another kind of worker throws
        val sdkWorkers = WorkerThreadPoolImpl(errorHandler)
        val throwing = ScheduledThreadPoolExecutor(1)
        val workers = listOf<Pair<BackgroundWorker, () -> Unit>>(
            sdkWorkers.backgroundWorker(Worker.Background.SessionPersistenceWorker) to {
                // wait for what the part's start queued, then close the pool as the SDK does when it shuts down
                sdkWorkers.backgroundWorker(Worker.Background.SessionPersistenceWorker).submit { }.get(5, TimeUnit.SECONDS)
                sdkWorkers.close()
            },
            BackgroundWorker(throwing) to {
                throwing.shutdown()
                assertTrue(throwing.awaitTermination(5, TimeUnit.SECONDS))
            },
        )
        workers.forEachIndexed { index, (worker, shutDown) ->
            telemetryService.appliedLimits.clear()
            val writer = createWriter(worker = worker)
            writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, "part-$index".padEnd(32, '0'))
            shutDown()

            report("after worker $index stopped")
            report("and again after worker $index stopped")

            assertEquals(listOf("state_journal_stopped" to AppliedLimitType.DROP), telemetryService.appliedLimits)
            // nothing reaches whoever reports, and the value is still the one every reader gets
            assertEquals("and again after worker $index stopped", recorder.current().valueOf("screen")?.text)

            // with no worker left nothing more can be written, not even the entry that says a journal stopped, so the file
            // holds what it held and nothing after it
            val entries = journalOf("part-$index".padEnd(32, '0'))
            assertEquals("opening:", entries.first().substringBefore(":") + ":")
            assertTrue(entries.toString(), entries.none { it == "stop" || it.startsWith("change:") })
        }
    }

    @Test
    fun `once the worker refuses work, the one change a running write still takes gets its event and nothing after it is taken`() {
        // the write task signals after each entry it has written and then waits to be let on, so the test can keep it running
        val written = Semaphore(0)
        val letOn = Semaphore(0)
        var refusing = false
        val worker = object : ScheduledThreadPoolExecutor(1) {
            override fun submit(task: Runnable): Future<*> {
                if (!refusing) {
                    return super.submit(task)
                }
                // by the time the refusal is reported, the running write has had the chance to take what was just queued
                letOn.release()
                written.tryAcquire(2, TimeUnit.SECONDS)
                throw RejectedExecutionException("shut down")
            }
        }
        val events = ArrayList<String>()
        val relay = StateEventRelay(
            worker = BackgroundWorker(BlockingScheduledExecutorService(clock, blockingMode = false)),
            logger = object : StateEventSink {
                override fun emitChange(
                    change: StateJournalRecord.Change,
                    previous: StateValue?,
                    after: StateSnapshot,
                ) {
                    synchronized(events) { events.add(change.value.text) }
                }

                override fun emitSnapshot(startTimeMs: Long, snapshot: StateSnapshot) = Unit
            },
            telemetryService = telemetryService,
            errorHandler = errorHandler,
        )
        recorder.replaySink = relay
        try {
            val writer = createWriter(
                worker = BackgroundWorker(worker),
                onStateJournalProgress = {
                    relay.onJournalProgress()
                    written.release()
                    letOn.acquire()
                },
            )
            writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, FIRST_PART)
            assertTrue(written.tryAcquire(5, TimeUnit.SECONDS))
            refusing = true

            report("taken by the running write")
            report("reported after the refusal")
            report("and one more")

            assertEquals(listOf("state_journal_stopped" to AppliedLimitType.DROP), telemetryService.appliedLimits)
            assertEquals(listOf("taken by the running write"), synchronized(events) { events.toList() })
        } finally {
            letOn.release(100)
            worker.shutdown()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        }
        assertEquals(listOf("opening:", "change:taken by the running write"), journalOf(FIRST_PART))
    }

    private fun report(value: String) {
        clock.tick(1)
        recorder.onUpdate(StateUpdate(state, value, false, clock.now()))
    }

    private fun createWriter(
        stateRecorder: StateRecorder? = recorder,
        worker: BackgroundWorker = BackgroundWorker(executor),
        onStateJournalProgress: () -> Unit = {},
    ) = SessionPartWriterImpl(
        sessionsDir = lazy { sessionsDir },
        worker = worker,
        configService = FakeConfigService(
            config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) }),
        ),
        uuidSource = TestUuidSource(),
        clock = clock,
        errorHandler = errorHandler,
        resourceSource = FakeEnvelopeResourceSource(),
        metadataSource = FakeEnvelopeMetadataSource(),
        currentSessionPartSpan = currentSessionPartSpan,
        inFlightSpanSource = { emptyList() },
        telemetryService = telemetryService,
        stateRecorder = stateRecorder,
        onStateJournalProgress = onStateJournalProgress,
    )

    private fun journalFile(sessionPartId: String): File {
        val directory = sessionsDir.list().orEmpty()
            .mapNotNull(SessionPartDirectory::fromDirName)
            .single { it.sessionPartId == sessionPartId }
        return File(File(sessionsDir, directory.dirName), "state_journal.pb")
    }

    private fun entriesOf(sessionPartId: String): List<StateJournalEntryProto> =
        StateJournalProto.ADAPTER.decode(journalFile(sessionPartId).readBytes()).entries

    /**
     * What the journal of a part holds, an entry at a time: an opening with the values it opens with, each change's value, and
     * whether it was ended.
     */
    private fun journalOf(sessionPartId: String): List<String> = entriesOf(sessionPartId).map { entry ->
        val opening = entry.opening
        val change = entry.change
        when {
            opening != null -> "opening:" + opening.values.joinToString(",") { it.value_ }
            change != null -> "change:" + change.value_
            entry.close != null -> "close"
            entry.limit_reached != null -> "limit"
            else -> "stop"
        }
    }

    private companion object {
        const val USER_SESSION_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val FIRST_PART = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val SECOND_PART = "cccccccccccccccccccccccccccccccc"
    }
}
