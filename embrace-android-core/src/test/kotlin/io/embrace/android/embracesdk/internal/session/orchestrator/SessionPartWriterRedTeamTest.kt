package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.envelope.metadata.EnvelopeMetadataSource
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSource
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectoryStore
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.measureTimeMillis

/**
 * Belongs at:
 * embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/session/orchestrator/SessionPartWriterRedTeamTest.kt
 *
 * Run with:
 * ./gradlew :embrace-android-core:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.session.orchestrator.SessionPartWriterRedTeamTest"
 */
internal class SessionPartWriterRedTeamTest {

    private companion object {
        private const val USER_SESSION_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val PART_1_ID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        private const val PART_2_ID = "cccccccccccccccccccccccccccccccc"
    }

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var currentSessionPartSpan: FakeCurrentSessionPartSpan

    private val metadataSource = EnvelopeMetadataSource { EnvelopeMetadata(userId = "user") }
    private val resourceSource = object : EnvelopeResourceSource {
        override fun getEnvelopeResource(): EnvelopeResource = EnvelopeResource(appVersion = "1.0.0")
        override fun add(key: String, value: String) = Unit
        override fun addChangeListener(listener: (EnvelopeResource) -> Unit) = Unit
    }

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions_split")
        clock = FakeClock()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        telemetryService = FakeInternalTelemetryService()
        val sessionSpan = FakeEmbraceSdkSpan(name = "emb-session", type = EmbType.Ux.Session).apply { start(clock.now()) }
        currentSessionPartSpan = FakeCurrentSessionPartSpan(clock).apply { sessionPartSpan = sessionSpan }
    }

    /**
     * Finding 2 (C2 / F2-18, F2-22): If a late completed-span write redirected from a sealed part runs on the
     * worker after `current = part2` was published on the main thread but before `directoryStore.create(part2)`
     * executes, `redirect()` calls `part2.completedSpans.write()` directly, tripping `SessionPartWriteTarget.giveUp`
     * and permanently abandoning all writes (including metadata) for part2.
     */
    @Test
    fun `redirecting spans onto a new part before its directory is created does not abandon the new part`() {
        val executor = BlockingScheduledExecutorService(clock, blockingMode = true)
        val worker = BackgroundWorker(executor)
        val directoryStore = SessionPartDirectoryStore(lazyOf(sessionsDir), worker, clock, errorHandler)
        val writer = createWriter(worker, directoryStore)

        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_1_ID)
        executor.runCurrentlyBlocked()
        writer.onSessionPartEnded(PART_1_ID, crashing = false)
        executor.runCurrentlyBlocked()

        // Queue a redirect task onto the worker ahead of part 2's directory creation, simulating a
        // debounced write from sealed part 1 that became due just before onSessionPartStarted(PART_2_ID).
        val redirectedSpan = completedSpan("redirected-span")
        worker.submit { writer.redirect(listOf(redirectedSpan)) }

        // Main thread starts part 2: queues directoryStore.create(part2) behind the due task and sets current = part2.
        clock.tick(100)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_2_ID)

        // Drain the worker: redirect runs first, then create(part2), then part2's metadata write.
        executor.moveForwardAndRunBlocked(SessionPartWriterImpl.COMPLETED_SPAN_WRITE_DELAY_MS)
        executor.runCurrentlyBlocked()

        val part2Dir = directoryStore.storedDirectories().single { it.sessionPartId == PART_2_ID }
        val reconstructed = SessionReconstructionService(lazyOf(sessionsDir), errorHandler).reconstruct(part2Dir)
        assertNotNull("Part 2 should not have been abandoned when redirect ran before create()", reconstructed)
        assertTrue(
            "Redirected span should survive in part 2",
            reconstructed?.envelope?.data?.spans?.any { it.name == "redirected-span" } == true,
        )
    }

    /**
     * Finding 4 (C2 / F2-15, F2-16): When a recording span schedules a 2,000 ms debounced snapshot write and then
     * stops (emptying the queue via remove()), TelemetryWriteScheduler.flush() returns early without calling disarm().
     * On JVM crash, BackgroundWorker.shutdownAndWait() blocks the crashing thread for ~2,000 ms waiting for the
     * uncancelled delayed task on ScheduledThreadPoolExecutor.
     */
    @Test
    fun `crash teardown does not stall for 2 seconds on an emptied debounced snapshot timer`() {
        val realExecutor = Executors.newSingleThreadScheduledExecutor()
        try {
            val worker = BackgroundWorker(realExecutor)
            val writer = createWriter(worker)

            writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_1_ID)
            val shortSpan = FakeEmbraceSdkSpan(name = "short-lived", type = EmbType.Performance.Default).apply {
                start(clock.now())
            }
            // Arms the 2,000 ms delayed task in spanSnapshotWrites.
            writer.onSpanSnapshotChanged(shortSpan)
            // Stops the span and removes it from the queue, leaving queue.size == 0 while trigger stays armed.
            shortSpan.stopWithErrorCode(errorCode = null, endTimeMs = clock.now() + 10)
            writer.onSpanSnapshotChanged(shortSpan)

            val elapsedMs = measureTimeMillis {
                writer.onSessionPartEnded(PART_1_ID, crashing = true)
                writer.onCrash()
            }
            assertTrue(
                "Crash drain stalled for ${elapsedMs}ms waiting on an uncancelled 2000ms delayed task",
                elapsedMs < 1_000L,
            )
        } finally {
            realExecutor.shutdownNow()
            realExecutor.awaitTermination(1, TimeUnit.SECONDS)
        }
    }

    /**
     * C2 / F2-7: A throwing onWritesComplete callback is caught and reported as SessionPartWritesCompleteFail
     * without escaping onto the worker thread.
     */
    @Test
    fun `a throwing onWritesComplete callback is reported and does not escape`() {
        val executor = BlockingScheduledExecutorService(clock, blockingMode = true)
        val worker = BackgroundWorker(executor)
        val writer = createWriter(worker, onWritesComplete = { error("reader submit failed") })

        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, PART_1_ID)
        executor.runCurrentlyBlocked()
        writer.onSessionPartEnded(PART_1_ID, crashing = false)
        executor.runCurrentlyBlocked()

        assertEquals(
            listOf(SdkErrorType.SessionPartWritesCompleteFail.toString()),
            errorHandler.sdkErrorMessages.map { it.msg },
        )
    }

    private fun createWriter(
        worker: BackgroundWorker,
        directoryStore: SessionPartDirectoryStore = SessionPartDirectoryStore(lazyOf(sessionsDir), worker, clock, errorHandler),
        onWritesComplete: () -> Unit = {},
    ): SessionPartWriterImpl = SessionPartWriterImpl(
        sessionsDir = lazyOf(sessionsDir),
        worker = worker,
        configService = FakeConfigService(config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) })),
        uuidSource = TestUuidSource(),
        clock = clock,
        errorHandler = errorHandler,
        resourceSource = resourceSource,
        metadataSource = metadataSource,
        currentSessionPartSpan = currentSessionPartSpan,
        inFlightSpanSource = { emptyList() },
        telemetryService = telemetryService,
        directoryStore = directoryStore,
        onWritesComplete = onWritesComplete,
    )

    private fun completedSpan(name: String): Span = Span(
        traceId = "trace-id",
        spanId = "span-$name",
        name = name,
        startTimeNanos = clock.now().millisToNanos(),
        endTimeNanos = (clock.now() + 10L).millisToNanos(),
        status = Span.Status.Ok,
        events = emptyList(),
        attributes = emptyList(),
        links = emptyList(),
    )
}
