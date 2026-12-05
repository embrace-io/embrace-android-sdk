package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeSectionRecorder
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.fakes.createOtelBehavior
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.config.remote.OtelKotlinSdkConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.resolved.AppStateConfig
import io.embrace.android.embracesdk.internal.config.resolved.AutoDataCaptureConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.envelope.metadata.EnvelopeMetadataSource
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSource
import io.embrace.android.embracesdk.internal.injection.WorkerThreadPoolImpl
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadata
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SpanCollection
import io.embrace.android.embracesdk.internal.session.persistence.SpanProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalProto
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalRecordProto
import io.embrace.android.embracesdk.internal.state.recorder.StateRecorder
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.utils.SystemTrace
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.Worker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal class SessionPartWriterImplTest {

    private companion object {
        private const val USER_SESSION_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        private const val SESSION_PART_ID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        private const val OTHER_SESSION_PART_ID = "cccccccccccccccccccccccccccccccc"
        private const val METADATA_FILE_NAME = "metadata.pb"
        private const val SPAN_SNAPSHOTS_FILE_NAME = "span_snapshots.pb"
        private const val COMPLETED_SPANS_FILE_NAME = "completed_spans.pb"
        private const val STATE_JOURNAL_FILE_NAME = "state_journal.pb"
        private const val GLOBAL_CHANGE_LIMIT = 10_000
        private const val ENVELOPE_VERSION = "0.1.0"
        private const val ENVELOPE_TYPE = "spans"
        private val SYMBOLS = mapOf("armeabi-v7a" to "my-symbols")
        private const val WORKER_WAIT_SECONDS = 5L
    }

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var recorder: FakeSectionRecorder

    private var writeCount = 0
    private var completedSpanCount = 0
    private var onMetadataRead: () -> Unit = {}
    private var stableContent = false
    private val metadataSource = EnvelopeMetadataSource {
        onMetadataRead()
        val read = writeCount++
        EnvelopeMetadata(userId = if (stableContent) "user" else "user$read")
    }

    private lateinit var sessionSpan: FakeEmbraceSdkSpan
    private lateinit var currentSessionPartSpan: FakeCurrentSessionPartSpan
    private var inFlightSpans: List<EmbraceSdkSpan> = emptyList()
    private var onSpanSnapshotsRead: () -> Unit = {}

    private var resourceCount = 0
    private val resourceSource = object : EnvelopeResourceSource {
        override fun getEnvelopeResource(): EnvelopeResource {
            val read = resourceCount++
            return EnvelopeResource(appVersion = if (stableContent) "resource" else "resource$read")
        }

        override fun add(key: String, value: String) = Unit

        override fun addChangeListener(listener: (EnvelopeResource) -> Unit) = Unit
    }

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions_split")
        clock = FakeClock()
        executor = BlockingScheduledExecutorService(clock, true)
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        telemetryService = FakeInternalTelemetryService()
        recorder = FakeSectionRecorder()
        SystemTrace.recorder = recorder
        writeCount = 0
        completedSpanCount = 0
        resourceCount = 0
        stableContent = false
        onMetadataRead = {}
        inFlightSpans = emptyList()
        onSpanSnapshotsRead = {}
        sessionSpan = FakeEmbraceSdkSpan(name = "span0", type = EmbType.Ux.Session).apply { start(clock.now()) }
        currentSessionPartSpan = FakeCurrentSessionPartSpan(clock).apply { sessionPartSpan = sessionSpan }
    }

    @After
    fun tearDown() {
        SystemTrace.recorder = null
    }

    @Test
    fun `a session part start creates a directory holding the metadata`() {
        val writer = createWriter()
        val startedAt = clock.now()
        writer.onSessionPartStarted(startedAt, USER_SESSION_ID, SESSION_PART_ID)

        val directory = sessionPartDirs().single()
        assertEquals(startedAt, directory.timestamp)
        assertEquals(USER_SESSION_ID, directory.userSessionId)
        assertEquals(SESSION_PART_ID, directory.sessionPartId)
        assertNoSdkErrors()
    }

    @Test
    fun `a state recorder that throws as a part starts is tracked and the part is still written`() {
        val writer = createWriter(stateRecorder = stateRecorder { error("no process identifier") })

        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        assertNotNull(partFile(SESSION_PART_ID, METADATA_FILE_NAME))
        assertEquals(0L, partFile(SESSION_PART_ID, STATE_JOURNAL_FILE_NAME)?.length() ?: 0L)
        assertSdkErrors("StateJournalLifecycleFail")
    }

    @Test
    fun `a state recorder that throws between two parts is tracked and both parts are still written`() {
        var failure: Throwable? = null
        val writer = createWriter(stateRecorder = stateRecorder { failure?.let { throw it } ?: "process" })
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        failure = IllegalStateException("no process identifier")
        clock.tick(10000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)
        drain()

        // the first part's journal opened and never got its close; the second part's never started
        assertNotNull(journalRecords(SESSION_PART_ID).single().opening)
        assertEquals(0L, partFile(OTHER_SESSION_PART_ID, STATE_JOURNAL_FILE_NAME)?.length() ?: 0L)
        assertNotNull(partFile(OTHER_SESSION_PART_ID, METADATA_FILE_NAME))
        assertSdkErrors("StateJournalLifecycleFail")
    }

    @Test
    fun `a part that starts while another is still open has that part's state journal closed first`() {
        val writer = createWriter(stateRecorder = stateRecorder { "process" })
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        clock.tick(10000)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)
        drain()

        assertNotNull(journalRecords(SESSION_PART_ID).last().close)
        assertNotNull(journalRecords(OTHER_SESSION_PART_ID).single().opening)
        assertTrue(errorHandler.sdkErrorMessages.any { it.msg == "SessionPartEndMissed" })
    }

    @Test
    fun `an ended part that no part follows is held until the transition is over, then closed and finished`() {
        var finished = 0
        val writer = createWriter(stateRecorder = stateRecorder { "process" }, onWritesComplete = { finished++ })
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        clock.tick(10000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()
        assertNull(journalRecords(SESSION_PART_ID).last().close)
        assertEquals(0, finished)

        writer.onSessionPartChangeEnded()
        drain()
        assertNotNull(journalRecords(SESSION_PART_ID).last().close)
        assertEquals(1, finished)
        assertNoSdkErrors()
    }

    @Test
    fun `a state reported once the sdk's own workers are shut down returns normally and its part's journal counts as stopped`() {
        val pool = WorkerThreadPoolImpl(errorHandler)
        val persistence = pool.backgroundWorker(Worker.Background.SessionPersistenceWorker)
        val args = FakeInstrumentationArgs(
            configService = FakeConfigService(
                config = EmbraceConfig(
                    appState = { AppStateConfig(journalRolloutEnabled = { true }) },
                    autoDataCapture = { AutoDataCaptureConfig(stateCaptureEnabled = { true }) },
                    persistence = { PersistenceConfig(multiFileEnabled = { true }) },
                ),
                otelBehavior = createOtelBehavior(
                    remoteCfg = RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 100.0f)),
                ),
            ),
            errorHandler = errorHandler,
            clock = clock,
            telemetryService = telemetryService,
        )
        val stateRecorder = stateRecorder { "process" }.apply { listenOn(args.eventBus) }
        val source = TestStateDataSource(args).apply { onDataCaptureEnabled() }
        val writer = createWriter(worker = persistence, stateRecorder = stateRecorder)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        // the worker's own thread writes what the journal opens with
        persistence.submit { }.get(WORKER_WAIT_SECONDS, TimeUnit.SECONDS)
        pool.close()

        source.onStateChange("after the shutdown", clock.now())
        source.onStateChange("and once more", clock.now())

        // both reports came back and both values took hold, while the journal stopped at the first of them
        assertEquals("test=and once more", stateRecorder.current().packed())
        assertEquals(1, telemetryService.appliedLimits.count { it.first == "state_journal_stopped" })
        assertNotNull(journalRecords(SESSION_PART_ID).single().opening)
        assertNoSdkErrors()
    }

    @Test
    fun `closing the writer gives the open state journal its close record`() {
        val writer = createWriter(stateRecorder = stateRecorder { "process" })
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        writer.close()
        drain()

        val records = journalRecords(SESSION_PART_ID)
        assertNotNull(records.first().opening)
        assertNotNull(records.last().close)
        assertNoSdkErrors()
    }

    @Test
    fun `each session part gets its own directory`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        clock.tick(10000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)

        val directories = sessionPartDirs()
        assertEquals(listOf(SESSION_PART_ID, OTHER_SESSION_PART_ID), directories.map { it.sessionPartId })
        assertNoSdkErrors()
    }

    @Test
    fun `a queued write targets the session part it was queued for`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)

        // start another part before the worker has had a chance to create the first directory
        clock.tick(10000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)

        val directories = sessionPartDirs()
        assertEquals(listOf(SESSION_PART_ID, OTHER_SESSION_PART_ID), directories.map { it.sessionPartId })
        assertNoSdkErrors()
    }

    @Test
    fun `nothing is written when multi file persistence is disabled`() {
        val writer = createWriter(enabled = false)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)

        assertEquals(emptyList<SessionPartDirectory>(), sessionPartDirs())
        assertEquals(0, resourceCount)
        assertNoSdkErrors()
    }

    @Test
    fun `metadata is written as soon as a session part starts`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        val metadata = checkNotNull(metadataIn(SESSION_PART_ID))
        assertEquals("user0", metadata.user_id)
        assertEquals(ENVELOPE_VERSION, metadata.envelope_version)
        assertEquals(ENVELOPE_TYPE, metadata.envelope_type)
        assertEquals(USER_SESSION_ID, metadata.user_session_id)
        assertEquals(SESSION_PART_ID, metadata.session_part_id)
        assertEquals("resource0", metadata.resource?.app_version)
        assertEquals(1, writeCount)
        assertEquals(1, resourceCount)
        assertNoSdkErrors()
    }

    @Test
    fun `a user info change rewrites the metadata on the worker`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        writer.onMetadataChanged()
        assertEquals("user0", metadataOnDisk(SESSION_PART_ID)?.user_id)

        drain()
        assertEquals("user1", metadataIn(SESSION_PART_ID)?.user_id)
        assertEquals(2, writeCount)
        assertNoSdkErrors()
    }

    @Test
    fun `queued metadata writes for a session part are coalesced into one write`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        repeat(4) { writer.onMetadataChanged() }
        drain()

        // the queued writes were superseded before they ran, so only the last one wrote
        assertEquals("user1", metadataIn(SESSION_PART_ID)?.user_id)
        assertEquals(2, writeCount)
        assertNoSdkErrors()
    }

    @Test
    fun `a user info change is not queued when multi file persistence is disabled`() {
        val writer = createWriter(enabled = false)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.onMetadataChanged()
        assertEquals(0, executor.submitCount)
        assertEquals(0, writeCount)
    }

    @Test
    fun `a user info change before any session part starts writes nothing`() {
        val writer = createWriter()
        writer.onMetadataChanged()
        assertEquals(emptyList<SessionPartDirectory>(), sessionPartDirs())
        assertEquals(0, writeCount)
        assertNoSdkErrors()
    }

    @Test
    fun `a session part directory that cannot be created is reported once and nothing is written`() {
        val writer = createWriter(sessionsDir = tempFolder.newFile("not_a_dir"))
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        assertSdkErrors("SessionPartDirectoryStoreFail", "SessionMetadataWriteFail")

        writer.onMetadataChanged()
        drain()
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()

        assertSdkErrors("SessionPartDirectoryStoreFail", "SessionMetadataWriteFail")
        assertEquals(0, writeCount)
    }

    @Test
    fun `the metadata carries the native symbol map`() {
        val writer = createWriter(configService = configService(enabled = true, nativeSymbolMap = SYMBOLS))
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        assertEquals(SYMBOLS, metadataIn(SESSION_PART_ID)?.shared_lib_symbol_mapping?.symbols)
        assertNoSdkErrors()
    }

    @Test
    fun `no symbol mapping is written when the SDK has no native symbols`() {
        val writer = createWriter(configService = configService(enabled = true, nativeSymbolMap = null))
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        assertNull(checkNotNull(metadataIn(SESSION_PART_ID)).shared_lib_symbol_mapping)
        assertNoSdkErrors()
    }

    @Test
    fun `each session part gets its own metadata`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        clock.tick(10000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)

        assertEquals(SESSION_PART_ID, metadataIn(SESSION_PART_ID)?.session_part_id)
        assertEquals(OTHER_SESSION_PART_ID, metadataIn(OTHER_SESSION_PART_ID)?.session_part_id)
        assertNoSdkErrors()
    }

    @Test
    fun `a user info change preserves the rest of the metadata`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        repeat(4) { writer.onMetadataChanged() }
        drain()

        with(checkNotNull(metadataIn(SESSION_PART_ID))) {
            assertEquals(ENVELOPE_VERSION, envelope_version)
            assertEquals(ENVELOPE_TYPE, envelope_type)
            assertEquals(USER_SESSION_ID, user_session_id)
            assertEquals(SESSION_PART_ID, session_part_id)
        }
        assertNoSdkErrors()
    }

    @Test
    fun `the session span is written as soon as a session part starts`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        val span = checkNotNull(sessionSpanIn(SESSION_PART_ID))
        assertEquals("span0", span.name)
        assertEquals(sessionSpan.traceId, span.trace_id)
        assertEquals(sessionSpan.spanId, span.span_id)
        assertNoSdkErrors()
    }

    @Test
    fun `each session part gets its own session span`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        clock.tick(10000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        sessionSpan = checkNotNull(currentSessionPartSpan.sessionPartSpan).apply { name = "span1" }
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)
        drain()

        assertEquals("span0", sessionSpanIn(SESSION_PART_ID)?.name)
        assertEquals("span1", sessionSpanIn(OTHER_SESSION_PART_ID)?.name)
        assertNoSdkErrors()
    }

    @Test
    fun `the span bound to the part is written even if the current session span is cleared`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)

        // the part ends before the worker drains, so the span captured at the start is the one written
        currentSessionPartSpan.sessionPartSpan = null
        drain()

        assertEquals("span0", sessionSpanIn(SESSION_PART_ID)?.name)
        assertNoSdkErrors()
    }

    @Test
    fun `a queued session span write persists the state at the time it runs`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        sessionSpan.name = "span1"
        drain()

        assertEquals("span1", sessionSpanIn(SESSION_PART_ID)?.name)
        assertNoSdkErrors()
    }

    @Test
    fun `no session span is written when there is no active session span`() {
        currentSessionPartSpan.sessionPartSpan = null
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        assertNull(sessionSpanIn(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a user info change leaves the session span untouched`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        sessionSpan.name = "span1"
        repeat(4) { writer.onMetadataChanged() }
        drain()

        assertEquals("span0", sessionSpanIn(SESSION_PART_ID)?.name)
        assertNoSdkErrors()
    }

    @Test
    fun `the session span is rewritten with an end time when the session part ends`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        assertNull(sessionSpanIn(SESSION_PART_ID)?.end_time_unix_nano)
        clock.tick(10000)
        val endedAt = clock.now()
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()

        val span = checkNotNull(sessionSpanIn(SESSION_PART_ID))
        assertEquals("span0", span.name)
        assertEquals(sessionSpan.spanId, span.span_id)
        assertEquals(endedAt.millisToNanos(), span.end_time_unix_nano)
        assertNoSdkErrors()
    }

    @Test
    fun `a session span change refreshes the session span for the current part`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        assertEquals("span0", sessionSpanIn(SESSION_PART_ID)?.name)

        clock.tick(2000)
        sessionSpan.name = "span1"
        writer.onSpanSnapshotChanged(sessionSpan)
        drain()

        assertEquals("span1", sessionSpanIn(SESSION_PART_ID)?.name)
        assertNoSdkErrors()
    }

    @Test
    fun `an ended session span is logged as a completed span and left in the snapshots`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        assertEquals(listOf("span0"), spanSnapshotNamesOnDisk(SESSION_PART_ID))

        clock.tick(10000)
        val endedAt = clock.now()
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()

        assertEquals(listOf("span0"), completedSpanNamesOnDisk(SESSION_PART_ID))
        assertEquals(listOf("span0"), spanSnapshotNamesOnDisk(SESSION_PART_ID))
        assertEquals(endedAt.millisToNanos(), sessionSpanOnDisk(SESSION_PART_ID)?.end_time_unix_nano)
        assertNoSdkErrors()
    }

    @Test
    fun `an in-flight session span is not logged as a completed span`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        assertEquals(emptyList<String>(), completedSpanNamesOnDisk(SESSION_PART_ID))
        assertNull(sessionSpanOnDisk(SESSION_PART_ID)?.end_time_unix_nano)
        assertNoSdkErrors()
    }

    @Test
    fun `the session span of an ended part is not carried over to the next one`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        val endedSpanId = sessionSpan.spanId

        clock.tick(10000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)
        drain()

        assertEquals(
            emptyList<String?>(),
            completedSpansOnDisk(OTHER_SESSION_PART_ID).map(SpanProto::span_id).filter { it == endedSpanId },
        )
        assertNoSdkErrors()
    }

    @Test
    fun `a session span change that arrives after its session part ended is dropped`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        clock.tick(10000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()

        File(sessionsDir, partDirs().single().dirName).deleteRecursively()
        writer.onSpanSnapshotChanged(sessionSpan)
        drain()
        assertNoSdkErrors()
    }

    @Test
    fun `the ended session span is written even if the current session span is cleared`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        clock.tick(10000)
        val endedAt = clock.now()
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        currentSessionPartSpan.sessionPartSpan = null
        drain()

        assertEquals(endedAt.millisToNanos(), sessionSpanIn(SESSION_PART_ID)?.end_time_unix_nano)
        assertNoSdkErrors()
    }

    @Test
    fun `a session part that ends before any session part starts writes nothing and is reported`() {
        val writer = createWriter()
        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()

        assertEquals(emptyList<SessionPartDirectory>(), sessionPartDirs())
        assertEquals(0, executor.submitCount)
        assertSdkErrors("SessionPartEndUnexpected")
    }

    @Test
    fun `a session part that ends twice is reported`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()
        assertNoSdkErrors()

        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()
        assertSdkErrors("SessionPartEndUnexpected")
    }

    @Test
    fun `a session part that ends after the writer closed is not reported`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.close()
        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()
        assertNoSdkErrors()
    }

    @Test
    fun `a session part started while another one is open is reported`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)

        clock.tick(10000)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)
        drain()

        assertSdkErrors("SessionPartEndMissed")
        assertEquals(
            "Session part started before the previous one ended",
            errorHandler.sdkErrorMessages.single().throwable?.message,
        )
    }

    @Test
    fun `an end for a session part other than the current one is reported`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        clock.tick(10000)
        writer.endPart()
        drain()
        val submitCount = executor.submitCount

        writer.onSessionPartEnded(OTHER_SESSION_PART_ID)
        drain()

        assertEquals(submitCount, executor.submitCount)

        assertNotNull(sessionSpanIn(SESSION_PART_ID)?.end_time_unix_nano)
        assertSdkErrors("SessionPartEndMissed")
        assertEquals(
            "Session part ended after another had started",
            errorHandler.sdkErrorMessages.single().throwable?.message,
        )
    }

    @Test
    fun `repeated session span changes keep the latest session span`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        repeat(4) { index ->
            clock.tick(2000)
            sessionSpan.name = "span${index + 1}"
            writer.onSpanSnapshotChanged(sessionSpan)
            drain()
        }

        assertEquals("span4", sessionSpanIn(SESSION_PART_ID)?.name)
        assertNoSdkErrors()
    }

    @Test
    fun `a session span change before any session part starts is a no-op`() {
        val writer = createWriter()
        writer.onSpanSnapshotChanged(sessionSpan)
        drain()

        assertEquals(emptyList<SessionPartDirectory>(), sessionPartDirs())
        assertEquals(0, executor.submitCount)
        assertNoSdkErrors()
    }

    @Test
    fun `a session span change writes nothing when the part started without a session span`() {
        currentSessionPartSpan.sessionPartSpan = null
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        writer.onSpanSnapshotChanged(sessionSpan)
        drain()

        assertNull(sessionSpanIn(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `queued session span writes are coalesced into one write`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        File(sessionsDir, partDirs().single().dirName).deleteRecursively()
        repeat(4) {
            clock.tick(2000)
            writer.onSpanSnapshotChanged(sessionSpan)
        }
        drain()

        assertEquals(listOf("SpanSnapshotsWriteFail"), errorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `a session part whose directory is gone is given up on after the first failed write`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        assertNoSdkErrors()
        File(sessionsDir, partDirs().single().dirName).deleteRecursively()

        repeat(10) { index ->
            clock.tick(2000)
            sessionSpan.name = "span${index + 1}"
            writer.onSpanSnapshotChanged(sessionSpan)
            writer.onMetadataChanged()
            writer.onSpanSnapshotChanged(inFlightSpan("dirty"))
            writer.onSpanCompleted(listOf(completedSpan("completed$index")))
            drain()
        }
        assertEquals(1, errorHandler.sdkErrorMessages.size)
    }

    @Test
    fun `the next session part is written after the previous one was given up on`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        File(sessionsDir, partDirs().single().dirName).deleteRecursively()

        clock.tick(2000)
        writer.onSpanSnapshotChanged(sessionSpan)
        drain()
        assertEquals(1, errorHandler.sdkErrorMessages.size)

        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        clock.tick(2000)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)
        drain()

        assertNotNull(sessionSpanIn(OTHER_SESSION_PART_ID))
        assertNotNull(metadataIn(OTHER_SESSION_PART_ID))
        assertEquals(1, errorHandler.sdkErrorMessages.size)
    }

    @Test
    fun `a coalesced session span write persists the latest snapshot`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        repeat(4) { index ->
            clock.tick(2000)
            sessionSpan.name = "span${index + 1}"
            writer.onSpanSnapshotChanged(sessionSpan)
        }
        drain()

        assertEquals("span4", sessionSpanIn(SESSION_PART_ID)?.name)
        assertNoSdkErrors()
    }

    @Test
    fun `a crash persists the queued session span without the worker being drained`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        clock.tick(10000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID, crashing = true)
        writer.onCrash()

        assertEquals(clock.now().millisToNanos(), sessionSpanOnDisk(SESSION_PART_ID)?.end_time_unix_nano)
        assertTrue(executor.isShutdown)
        assertNoSdkErrors()
    }

    @Test
    fun `a crash never announces its writes as complete even if the seal runs before the crash flush`() {
        val events = mutableListOf<String>()
        val writer = createWriter(onWritesComplete = { events.add("writes-complete") })
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        clock.tick(10000)
        writer.endPart()
        val expectedEndTimeNanos = clock.now().millisToNanos()
        writer.onSessionPartEnded(SESSION_PART_ID, crashing = true)
        drain()
        writer.onCrash()

        assertEquals(emptyList<String>(), events)
        assertEquals(expectedEndTimeNanos, sessionSpanOnDisk(SESSION_PART_ID)?.end_time_unix_nano)
        assertNoSdkErrors()
    }

    @Test
    fun `a crash flushes the debounced writes before the worker is shut down`() {
        val events = mutableListOf<String>()
        val recordingExecutor = ShutdownRecordingExecutor(executor) { events.add("shutdown") }
        executor.blockingMode = false
        onMetadataRead = { events.add("metadata-write") }

        val writer = createWriter(worker = BackgroundWorker(recordingExecutor))
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        assertEquals(listOf("metadata-write"), events)
        events.clear()

        writer.onMetadataChanged()
        assertEquals(emptyList<String>(), events)

        writer.onCrash()
        assertEquals(listOf("metadata-write", "shutdown"), events)
        assertEquals("user1", metadataOnDisk(SESSION_PART_ID)?.user_id)
        assertNoSdkErrors()
    }

    @Test
    fun `a debounced write runs before the part's writes are announced as complete`() {
        var endTimeAtCompletion: Long? = null
        val writer = createWriter(
            onWritesComplete = {
                endTimeAtCompletion = sessionSpanOnDisk(SESSION_PART_ID)?.end_time_unix_nano
            },
        )
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        clock.tick(10000)
        writer.endPart()
        val expectedEndTimeNanos = clock.now().millisToNanos()
        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()

        assertEquals(expectedEndTimeNanos, endTimeAtCompletion)
        assertNoSdkErrors()
    }

    @Test
    fun `the first write of a session part is not debounced`() {
        executor.blockingMode = false
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)

        assertEquals("user0", metadataOnDisk(SESSION_PART_ID)?.user_id)
        assertEquals("span0", sessionSpanOnDisk(SESSION_PART_ID)?.name)
        assertEquals(0, executor.scheduledTasksCount())
        assertNoSdkErrors()
    }

    @Test
    fun `a write after the first one waits out its delay`() {
        executor.blockingMode = false
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.onMetadataChanged()
        assertEquals("user0", metadataOnDisk(SESSION_PART_ID)?.user_id)

        executor.moveForwardAndRunBlocked(SessionPartWriterImpl.METADATA_WRITE_DELAY_MS)
        assertEquals("user1", metadataOnDisk(SESSION_PART_ID)?.user_id)
        assertNoSdkErrors()
    }

    @Test
    fun `each write queue is armed with its own delay`() {
        val delays = mutableListOf<Long>()
        val writer = createWriter(worker = BackgroundWorker(DelayRecordingExecutor(executor, delays)))
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        // both writes a part starts with go straight onto the worker, so neither is scheduled
        assertEquals(emptyList<Long>(), delays)
        delays.clear()

        writer.onMetadataChanged()
        assertEquals(listOf(SessionPartWriterImpl.METADATA_WRITE_DELAY_MS), delays)
        delays.clear()

        writer.onSpanCompleted(listOf(completedSpan("network-request")))
        assertEquals(listOf(SessionPartWriterImpl.COMPLETED_SPAN_WRITE_DELAY_MS), delays)
        delays.clear()

        writer.onSpanSnapshotChanged(inFlightSpan("view-load"))
        assertEquals(listOf(SessionPartWriterImpl.SPAN_SNAPSHOT_WRITE_DELAY_MS), delays)
        delays.clear()

        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        assertEquals(emptyList<Long>(), delays)
        drain()
        assertNoSdkErrors()
    }

    @Test
    fun `a write racing with the end of a session part is not queued for it`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        assertEquals(1, writeCount)

        // simulate another thread reporting a change while the session part is finalised
        onSpanSnapshotsRead = {
            onSpanSnapshotsRead = {}
            writer.onMetadataChanged()
        }
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()

        // the change arrived after the part stopped being current, so it is not written to it
        assertEquals(1, writeCount)
        assertEquals("user0", metadataOnDisk(SESSION_PART_ID)?.user_id)
        assertNoSdkErrors()
    }

    @Test
    fun `a completed span racing with the end of a session part is carried over`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        onSpanSnapshotsRead = {
            onSpanSnapshotsRead = {}
            writer.onSpanCompleted(listOf(completedSpan("network-request")))
        }
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()

        assertEquals(listOf("span0"), completedSpanNamesIn(SESSION_PART_ID))

        clock.tick(1000)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)

        assertEquals(listOf("network-request"), completedSpanNamesIn(OTHER_SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `spans queued on a part that seals before the write runs are logged against the current part bar its session span`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        val spans = mutableListOf(completedSpan("network-request"))
        writer.onSpanCompleted(
            RacingSpanList(spans) {
                spans += currentSessionPartSpan.endSession(startNewSession = true)
                writer.onSessionPartEnded(SESSION_PART_ID)
                clock.tick(1000)
                writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)
            },
        )
        assertEquals(listOf("network-request"), completedSpanNamesIn(OTHER_SESSION_PART_ID))
        assertSdkErrors("OrphanedSessionSpan")
    }

    @Test
    fun `a write armed as a session part ends is flushed into it before it is sealed`() {
        val events = mutableListOf<String>()
        onMetadataRead = { events.add("metadata-write") }
        lateinit var writer: SessionPartWriterImpl

        val hooked = ScheduleHookExecutor(executor) {
            writer.endPart()
            writer.onSessionPartEnded(SESSION_PART_ID)
        }
        writer = createWriter(
            worker = BackgroundWorker(hooked),
            onWritesComplete = { events.add("writes-complete") },
        )
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        events.clear()

        writer.onMetadataChanged()
        drain()

        // the write is flushed by the part ending, so it lands before the part is sealed
        assertEquals(listOf("metadata-write", "writes-complete"), events)
        assertEquals("user1", metadataOnDisk(SESSION_PART_ID)?.user_id)
        assertNoSdkErrors()
    }

    @Test
    fun `completed spans still waiting out their delay are logged against the part that ends`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        writer.onSpanCompleted(listOf(completedSpan("network-request")))
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        assertEquals(listOf("network-request", "span0"), completedSpanNamesIn(SESSION_PART_ID))

        clock.tick(1000)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)

        assertEquals(emptyList<String?>(), completedSpanNamesIn(OTHER_SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a write racing with a crash is dropped rather than run on the crashing thread`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        inFlightSpans = listOf(inFlightSpan("network-request"))
        onSpanSnapshotsRead = {
            onSpanSnapshotsRead = {}
            writer.onCrash()
        }
        clock.tick(1000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)

        // the crash lands while the new part reads its in-flight spans, so its directory exists but
        // the seed is never queued onto the worker the crash shut down
        assertTrue(executor.isShutdown)
        assertEquals(listOf("span0"), spanSnapshotNamesOnDisk(SESSION_PART_ID))
        assertNull(spanSnapshotNamesOnDisk(OTHER_SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a write that has already started is not cancelled`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)

        // supersede the metadata write from inside the metadata write itself
        onMetadataRead = {
            onMetadataRead = {}
            writer.onMetadataChanged()
        }
        drainOnce()

        assertEquals("user0", metadataOnDisk(SESSION_PART_ID)?.user_id)
        assertEquals(1, writeCount)

        // the write queued while the other one ran is still pending, and runs next
        drainOnce()
        assertEquals("user1", metadataOnDisk(SESSION_PART_ID)?.user_id)
        assertEquals(2, writeCount)
        assertNoSdkErrors()
    }

    @Test
    fun `a crash persists the telemetry queued when the session part started`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.onCrash()

        assertEquals(listOf(SESSION_PART_ID), partDirs().map(SessionPartDirectory::sessionPartId))
        assertEquals("resource0", metadataOnDisk(SESSION_PART_ID)?.resource?.app_version)
        assertEquals("user0", metadataOnDisk(SESSION_PART_ID)?.user_id)
        assertEquals("span0", sessionSpanOnDisk(SESSION_PART_ID)?.name)
        assertNoSdkErrors()
    }

    @Test
    fun `a session part end does not rewrite unchanged metadata`() {
        stableContent = true
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        assertTrue(checkNotNull(partFile(SESSION_PART_ID, METADATA_FILE_NAME)).delete())
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()

        assertNull(partFile(SESSION_PART_ID, METADATA_FILE_NAME))
        assertNoSdkErrors()
    }

    @Test
    fun `a crash does not rewrite unchanged metadata`() {
        stableContent = true
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        assertTrue(checkNotNull(partFile(SESSION_PART_ID, METADATA_FILE_NAME)).delete())
        writer.onCrash()

        assertNull(partFile(SESSION_PART_ID, METADATA_FILE_NAME))
        assertNoSdkErrors()
    }

    @Test
    fun `queued writes for different files do not cancel each other`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.onMetadataChanged()
        drain()

        assertEquals("user0", metadataIn(SESSION_PART_ID)?.user_id)
        assertEquals(1, writeCount)
        assertEquals("span0", sessionSpanIn(SESSION_PART_ID)?.name)
        assertNoSdkErrors()
    }

    @Test
    fun `the in-flight spans are written as soon as a session part starts`() {
        val writer = createWriter()
        inFlightSpans = listOf(inFlightSpan("network-request"))
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        assertEquals(listOf("network-request"), inFlightSpanNamesIn(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `the in-flight spans are not rewritten when the session part ends`() {
        val writer = createWriter()
        inFlightSpans = listOf(inFlightSpan("network-request"))
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        clock.tick(1000)
        inFlightSpans = listOf(inFlightSpan("view-load"))
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)

        assertEquals(listOf("network-request"), inFlightSpanNamesIn(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `an empty span snapshots file is written when nothing is in flight`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        assertEquals(emptyList<String>(), inFlightSpanNamesIn(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a span source that throws when a session part starts is reported and does not stop the part`() {
        val writer = createWriter()
        onSpanSnapshotsRead = {
            onSpanSnapshotsRead = {}
            error("span source failed")
        }
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        assertSdkErrors("SpanSnapshotsWriteFail")
        assertEquals("user0", metadataOnDisk(SESSION_PART_ID)?.user_id)
        assertNull(spanSnapshotNamesOnDisk(SESSION_PART_ID))

        writer.onSpanCompleted(listOf(completedSpan("network-request")))
        assertEquals(listOf("network-request"), completedSpanNamesIn(SESSION_PART_ID))
    }

    @Test
    fun `a span snapshot change is appended to the spans already logged`() {
        val writer = createWriter()
        inFlightSpans = listOf(inFlightSpan("network-request"))
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        val viewLoad = inFlightSpan("view-load")
        inFlightSpans = inFlightSpans + viewLoad
        writer.onSpanSnapshotChanged(viewLoad)

        // the change costs one record rather than a rewrite of everything in flight
        assertEquals(listOf("network-request", "view-load"), inFlightSpanNamesIn(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a span snapshot change is written when the queued write runs rather than when it is queued`() {
        var reads = 0
        onSpanSnapshotsRead = { reads++ }
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        assertEquals(1, reads)

        inFlightSpans = listOf(inFlightSpan("network-request"))
        writer.onSpanSnapshotChanged(inFlightSpans.single())
        assertEquals(emptyList<String>(), inFlightSpanNamesOnDisk(SESSION_PART_ID))

        drain()
        assertEquals(listOf("network-request"), inFlightSpanNamesOnDisk(SESSION_PART_ID))

        assertEquals(1, reads)
        assertNoSdkErrors()
    }

    @Test
    fun `a burst of span snapshot changes is coalesced into one append`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        val viewLoad = inFlightSpan("view-load")
        inFlightSpans = listOf(viewLoad)
        repeat(4) {
            clock.tick(1000)
            writer.onSpanSnapshotChanged(viewLoad)
        }
        drain()

        assertEquals(
            listOf("span0", "view-load"),
            spanSnapshotNamesOnDisk(SESSION_PART_ID),
        )
        assertNoSdkErrors()
    }

    @Test
    fun `a change to another span does not log the session span again`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        val viewLoad = inFlightSpan("view-load")
        inFlightSpans = listOf(viewLoad)
        writer.onSpanSnapshotChanged(viewLoad)
        drain()

        assertEquals(listOf("span0", "view-load"), spanSnapshotNamesOnDisk(SESSION_PART_ID))
        assertEquals("span0", sessionSpanIn(SESSION_PART_ID)?.name)
        assertNoSdkErrors()
    }

    @Test
    fun `a session span change is logged once for the session span alone`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        clock.tick(2000)
        sessionSpan.name = "span1"
        writer.onSpanSnapshotChanged(sessionSpan)
        drain()

        assertEquals(listOf("span0", "span1"), spanSnapshotNamesOnDisk(SESSION_PART_ID))
        assertEquals("span1", sessionSpanIn(SESSION_PART_ID)?.name)
        assertNoSdkErrors()
    }

    @Test
    fun `the in-flight spans persisted for a session part are the ones it ended with`() {
        val writer = createWriter()
        inFlightSpans = listOf(inFlightSpan("network-request"))
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        clock.tick(1000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        inFlightSpans = listOf(inFlightSpan("next-part-span"))
        drain()

        assertEquals(listOf("network-request"), inFlightSpanNamesOnDisk(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `the in-flight spans persisted for a session part are the ones it started with`() {
        val writer = createWriter()
        inFlightSpans = listOf(inFlightSpan("network-request"))
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)

        clock.tick(1000)
        inFlightSpans = listOf(inFlightSpan("later-span"))
        drain()

        assertEquals(listOf("network-request"), inFlightSpanNamesOnDisk(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a span snapshot change is dropped once another session part has started`() {
        val writer = createWriter()
        inFlightSpans = listOf(inFlightSpan("network-request"))
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        writer.onSpanSnapshotChanged(inFlightSpans.single())

        clock.tick(10000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        inFlightSpans = listOf(inFlightSpan("next-part-span"))
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)
        drain()

        assertEquals(listOf("network-request", "network-request"), inFlightSpanNamesOnDisk(SESSION_PART_ID))
        assertEquals(listOf("next-part-span"), inFlightSpanNamesOnDisk(OTHER_SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `an in-flight span is snapshotted when its write runs rather than when it is queued`() {
        val writer = createWriter()
        val span = inFlightSpan("network-request")
        inFlightSpans = listOf(span)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        span.name = "view-load"
        drain()

        assertEquals(listOf("view-load"), inFlightSpanNamesOnDisk(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a span snapshot change before any session part starts writes nothing`() {
        val writer = createWriter()
        writer.onSpanSnapshotChanged(inFlightSpan("network-request"))

        assertEquals(emptyList<SessionPartDirectory>(), sessionPartDirs())
        assertEquals(0, executor.submitCount)
        assertNoSdkErrors()
    }

    @Test
    fun `a span snapshot change after a session part ended is not written to it`() {
        val writer = createWriter()
        inFlightSpans = listOf(inFlightSpan("network-request"))
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        clock.tick(1000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()

        inFlightSpans = listOf(inFlightSpan("view-load"))
        writer.onSpanSnapshotChanged(inFlightSpans.single())

        assertEquals(listOf("network-request"), inFlightSpanNamesIn(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a span that stops before its write runs is not snapshotted`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        val span = inFlightSpan("view-load")
        inFlightSpans = listOf(span)
        writer.onSpanSnapshotChanged(span)

        span.stop()
        inFlightSpans = emptyList()
        writer.onSpanSnapshotChanged(span)
        drain()

        assertEquals(emptyList<String>(), inFlightSpanNamesOnDisk(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a span that stops after its write runs is left in the snapshots`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        val span = inFlightSpan("view-load")
        inFlightSpans = listOf(span)
        writer.onSpanSnapshotChanged(span)
        drain()
        assertEquals(listOf("view-load"), inFlightSpanNamesOnDisk(SESSION_PART_ID))

        span.stop()
        inFlightSpans = emptyList()
        writer.onSpanSnapshotChanged(span)
        drain()
        assertEquals(listOf("view-load"), inFlightSpanNamesOnDisk(SESSION_PART_ID))

        clock.tick(1000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)

        assertEquals(listOf("view-load"), inFlightSpanNamesIn(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `the next part's session span is left out of the ending part's snapshots`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        assertEquals(listOf(sessionSpan.spanId), snapshotSessionSpanIdsIn(SESSION_PART_ID))

        val endedSpanId = sessionSpan.spanId
        clock.tick(10000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)

        assertTrue(checkNotNull(currentSessionPartSpan.current()).isRecording)
        assertEquals(listOf(endedSpanId), snapshotSessionSpanIdsIn(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a session span change is written like any other span change`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        clock.tick(2000)
        sessionSpan.name = "span1"
        writer.onSpanSnapshotChanged(sessionSpan)

        assertEquals(emptyList<String>(), inFlightSpanNamesIn(SESSION_PART_ID))
        assertEquals("span1", sessionSpanIn(SESSION_PART_ID)?.name)
        assertNoSdkErrors()
    }

    @Test
    fun `a span that changes between session parts is picked up by the next part`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()

        val span = inFlightSpan("view-load")
        inFlightSpans = listOf(span)
        writer.onSpanSnapshotChanged(span)

        clock.tick(1000)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)

        assertEquals(listOf("view-load"), inFlightSpanNamesIn(OTHER_SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a span snapshot change is ignored when multi file persistence is disabled`() {
        val writer = createWriter(enabled = false)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.onSpanSnapshotChanged(inFlightSpan("network-request"))

        assertEquals(emptyList<SessionPartDirectory>(), sessionPartDirs())
        assertEquals(0, executor.submitCount)
        assertNoSdkErrors()
    }

    @Test
    fun `no span snapshots are written once a crash has been handled`() {
        val writer = createWriter()
        inFlightSpans = listOf(inFlightSpan("network-request"))
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.onCrash()
        val submitCount = executor.submitCount

        inFlightSpans = listOf(inFlightSpan("view-load"))
        writer.onSpanSnapshotChanged(inFlightSpans.single())

        assertEquals(submitCount, executor.submitCount)
        assertEquals(listOf("network-request"), inFlightSpanNamesOnDisk(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `no further writes are made once a crash has been handled`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.onCrash()
        val submitCount = executor.submitCount

        clock.tick(2000)
        sessionSpan.name = "span1"
        writer.onSpanSnapshotChanged(sessionSpan)
        writer.onMetadataChanged()
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)

        // the worker is sealed by the drain, so queueing anything onto it would be silently
        // discarded - the writer has to stop instead, leaving the crash-time state on disk
        assertEquals(submitCount, executor.submitCount)
        assertEquals("span0", sessionSpanOnDisk(SESSION_PART_ID)?.name)
        assertNull(sessionSpanOnDisk(SESSION_PART_ID)?.end_time_unix_nano)
        assertNoSdkErrors()
    }

    @Test
    fun `a session part started after a crash is not written`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.onCrash()
        val submitCount = executor.submitCount
        clock.tick(2000)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)

        assertEquals(listOf(SESSION_PART_ID), partDirs().map(SessionPartDirectory::sessionPartId))
        assertEquals(submitCount, executor.submitCount)
        assertNoSdkErrors()
    }

    @Test
    fun `a crash does not drain the worker when multi file persistence is disabled`() {
        val writer = createWriter(enabled = false)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.onCrash()

        assertEquals(emptyList<SessionPartDirectory>(), partDirs())
        assertFalse(executor.isShutdown)
        assertNoSdkErrors()
    }

    @Test
    fun `a completed span is appended to the log`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        writer.onSpanCompleted(listOf(completedSpan("network-request")))

        assertEquals(listOf("network-request"), completedSpanNamesIn(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `completed spans are appended in the order they are reported`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        writer.onSpanCompleted(listOf(completedSpan("first"), completedSpan("second")))
        writer.onSpanCompleted(listOf(completedSpan("third")))

        assertEquals(listOf("first", "second", "third"), completedSpanNamesIn(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a span completing does not supersede the spans already buffered`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        // the two batches are buffered into one write, but neither span may be dropped
        writer.onSpanCompleted(listOf(completedSpan("first")))
        writer.onSpanCompleted(listOf(completedSpan("second")))
        drain()

        assertEquals(listOf("first", "second"), completedSpanNamesIn(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a session part in which nothing completes writes no log`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        assertNull(partFile(SESSION_PART_ID, COMPLETED_SPANS_FILE_NAME))
        assertNoSdkErrors()
    }

    @Test
    fun `an empty batch of completed spans queues no write`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()
        val submitCount = executor.submitCount

        writer.onSpanCompleted(emptyList())

        assertEquals(submitCount, executor.submitCount)
        assertNull(partFile(SESSION_PART_ID, COMPLETED_SPANS_FILE_NAME))
        assertNoSdkErrors()
    }

    @Test
    fun `each session part logs the spans that completed while it was active`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.onSpanCompleted(listOf(completedSpan("first")))

        clock.tick(10000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)
        writer.onSpanCompleted(listOf(completedSpan("second")))

        // the first part's own session span is logged alongside what completed while it was active
        assertEquals(listOf("first", "span0"), completedSpanNamesIn(SESSION_PART_ID))
        assertEquals(listOf("second"), completedSpanNamesIn(OTHER_SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `completed spans before any session part starts are held and logged against the first part`() {
        val writer = createWriter()
        writer.onSpanCompleted(listOf(completedSpan("network-request")))
        assertEquals(emptyList<SessionPartDirectory>(), sessionPartDirs())
        assertEquals(0, executor.submitCount)

        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        assertEquals(listOf("network-request"), completedSpanNamesIn(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `completed spans after a session part ended are logged against the next part`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        drain()

        writer.onSpanCompleted(listOf(completedSpan("carried-over")))
        drain()
        assertEquals(listOf("span0"), completedSpanNamesOnDisk(SESSION_PART_ID))

        clock.tick(10000)
        recorder.sections.clear()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)

        assertEquals(listOf("carried-over"), completedSpanNamesIn(OTHER_SESSION_PART_ID))
        assertEquals(listOf("span0"), completedSpanNamesOnDisk(SESSION_PART_ID))
        assertEquals(
            listOf("mf-write-metadata", "mf-write-completed-spans"),
            recorder.sections.filter { it == "mf-write-metadata" || it == "mf-write-completed-spans" },
        )
        assertNoSdkErrors()
    }

    @Test
    fun `completed spans while a session part is open are logged against it rather than held`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        drain()

        writer.onSpanCompleted(listOf(completedSpan("network-request")))
        drain()
        assertEquals(listOf("network-request"), completedSpanNamesOnDisk(SESSION_PART_ID))

        clock.tick(10000)
        writer.endPart()
        writer.onSessionPartEnded(SESSION_PART_ID)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, OTHER_SESSION_PART_ID)

        assertEquals(emptyList<String?>(), completedSpanNamesIn(OTHER_SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `spans held past the limit are dropped and counted as an applied limit`() {
        val writer = createWriter()
        writer.onSpanCompleted(List(1002) { completedSpan("held-$it") })

        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)

        assertEquals(1000, completedSpanNamesIn(SESSION_PART_ID).size)
        assertEquals(
            List(2) { "carried_over_span" to AppliedLimitType.DROP },
            telemetryService.appliedLimits,
        )
        assertNoSdkErrors()
    }

    @Test
    fun `completed spans are ignored when multi file persistence is disabled`() {
        val writer = createWriter(enabled = false)
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.onSpanCompleted(listOf(completedSpan("network-request")))

        assertEquals(emptyList<SessionPartDirectory>(), sessionPartDirs())
        assertEquals(0, executor.submitCount)
        assertNoSdkErrors()
    }

    @Test
    fun `a completed span batch is owned while writes are accepted`() {
        val writer = createWriter()
        assertTrue(writer.onSpanCompleted(listOf(completedSpan("held"))))

        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        assertTrue(writer.onSpanCompleted(listOf(completedSpan("written"))))
        assertTrue(writer.onSpanCompleted(emptyList()))

        writer.onCrash()
        assertFalse(writer.onSpanCompleted(listOf(completedSpan("dropped"))))
        assertNoSdkErrors()
    }

    @Test
    fun `a completed span batch is not owned when multi file persistence is disabled`() {
        assertFalse(createWriter(enabled = false).onSpanCompleted(listOf(completedSpan("network-request"))))
    }

    @Test
    fun `no completed spans are appended once a crash has been handled`() {
        val writer = createWriter()
        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        writer.onSpanCompleted(listOf(completedSpan("first")))
        writer.onCrash()
        val submitCount = executor.submitCount

        writer.onSpanCompleted(listOf(completedSpan("second")))

        assertEquals(submitCount, executor.submitCount)
        assertEquals(listOf("first"), completedSpanNamesOnDisk(SESSION_PART_ID))
        assertNoSdkErrors()
    }

    @Test
    fun `a session span that completes with no active session part is dropped`() {
        val writer = createWriter()
        clock.tick(10000)
        writer.endPart()
        drain()

        writer.onSessionPartStarted(clock.now(), USER_SESSION_ID, SESSION_PART_ID)
        assertEquals(emptyList<SpanProto>(), completedSessionSpansIn(SESSION_PART_ID))
        assertSdkErrors("OrphanedSessionSpan")
    }

    /**
     * Records the delay that each write is armed with.
     */
    private class DelayRecordingExecutor(
        private val delegate: ScheduledExecutorService,
        private val delays: MutableList<Long>,
    ) : ScheduledExecutorService by delegate {

        override fun schedule(command: Runnable?, delay: Long, unit: TimeUnit?): ScheduledFuture<*> {
            delays.add(delay)
            return delegate.schedule(command, delay, unit)
        }
    }

    private class ScheduleHookExecutor(
        private val delegate: ScheduledExecutorService,
        private val onFirstSchedule: () -> Unit,
    ) : ScheduledExecutorService by delegate {

        private var hooked = false

        override fun schedule(command: Runnable?, delay: Long, unit: TimeUnit?): ScheduledFuture<*> {
            if (!hooked && delay > 0) {
                hooked = true
                onFirstSchedule()
            }
            return delegate.schedule(command, delay, unit)
        }
    }

    private class RacingSpanList(
        private val spans: MutableList<Span>,
        private val onFirstIteration: () -> Unit,
    ) : AbstractList<Span>() {

        private var hooked = false

        override val size: Int
            get() = spans.size

        override fun get(index: Int): Span = spans[index]

        override fun iterator(): Iterator<Span> {
            if (!hooked) {
                hooked = true
                onFirstIteration()
            }
            return super.iterator()
        }
    }

    private class ShutdownRecordingExecutor(
        private val delegate: ScheduledExecutorService,
        private val onShutdown: () -> Unit,
    ) : ScheduledExecutorService by delegate {

        override fun shutdown() {
            onShutdown()
            delegate.shutdown()
        }
    }

    private fun inFlightSpan(name: String) =
        FakeEmbraceSdkSpan(name = name).apply { start(clock.now()) }

    private fun completedSpan(name: String) = Span(
        traceId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
        spanId = "aaaaaaaaaaaa${1000 + completedSpanCount++}",
        name = name,
        startTimeNanos = clock.now().millisToNanos(),
        endTimeNanos = (clock.now() + 1000).millisToNanos(),
    )

    private fun activeSpans(): List<EmbraceSdkSpan> =
        listOfNotNull(currentSessionPartSpan.current()?.takeIf { it.isRecording }) + inFlightSpans

    private fun SessionPartWriter.endPart() {
        val ended = currentSessionPartSpan.endSession(startNewSession = true)
        onSpanSnapshotChanged(sessionSpan)
        onSpanCompleted(ended)
    }

    private fun createWriter(
        enabled: Boolean = true,
        configService: FakeConfigService = configService(enabled),
        sessionsDir: File = this.sessionsDir,
        worker: BackgroundWorker = BackgroundWorker(executor),
        onWritesComplete: () -> Unit = {},
        stateRecorder: StateRecorder? = null,
    ) = SessionPartWriterImpl(
        lazy { sessionsDir },
        worker,
        configService,
        TestUuidSource(),
        clock,
        errorHandler,
        resourceSource,
        metadataSource,
        currentSessionPartSpan,
        {
            onSpanSnapshotsRead()
            activeSpans()
        },
        telemetryService,
        stateRecorder = stateRecorder,
        onWritesComplete = onWritesComplete,
    )

    private fun configService(
        enabled: Boolean,
        nativeSymbolMap: Map<String, String>? = emptyMap(),
    ) = FakeConfigService(
        nativeSymbolMap = nativeSymbolMap,
        config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { enabled }) }),
    )

    private fun drain() = executor.drainWrites()

    private fun drainOnce() {
        executor.moveForwardAndRunBlocked(WRITE_DRAIN_TICK_MS)
    }

    /**
     * Drains the session persistence worker and returns the session part directories on disk, in
     * the order they will be delivered.
     */
    private fun sessionPartDirs(): List<SessionPartDirectory> {
        drain()
        return partDirs()
    }

    private fun partDirs(): List<SessionPartDirectory> =
        (sessionsDir.list() ?: emptyArray())
            .mapNotNull(SessionPartDirectory::fromDirName)
            .sortedWith(SessionPartDirectory.comparator)

    private fun metadataIn(sessionPartId: String): SessionMetadata? {
        drain()
        return metadataOnDisk(sessionPartId)
    }

    private fun metadataOnDisk(sessionPartId: String): SessionMetadata? =
        partFile(sessionPartId, METADATA_FILE_NAME)?.inputStream()?.use(SessionMetadata.ADAPTER::decode)

    private fun sessionSpanIn(sessionPartId: String): SpanProto? {
        drain()
        return sessionSpanOnDisk(sessionPartId)
    }

    /**
     * The session span persisted for [sessionPartId]: logged as a completed span once its part has
     * ended, and held in the span snapshots until then.
     */
    private fun sessionSpanOnDisk(sessionPartId: String): SpanProto? =
        completedSpansOnDisk(sessionPartId).lastOrNull(::isSessionSpan)
            ?: spanSnapshotsOnDisk(sessionPartId).lastOrNull(::isSessionSpan)

    private fun isSessionSpan(span: SpanProto): Boolean =
        span.attributes.any { it.key == "emb.type" && it.value_ == "ux.session" }

    private fun inFlightSpanNamesIn(sessionPartId: String): List<String?>? {
        drain()
        return inFlightSpanNamesOnDisk(sessionPartId)
    }

    /**
     * The names of the spans snapshotted for a session part, other than its session span.
     */
    private fun inFlightSpanNamesOnDisk(sessionPartId: String): List<String?>? =
        spanSnapshotNamesOnDisk(sessionPartId, includeSessionSpan = false)

    private fun spanSnapshotNamesOnDisk(
        sessionPartId: String,
        includeSessionSpan: Boolean = true,
    ): List<String?>? =
        spanSnapshotsOnDisk(sessionPartId)
            .takeIf { partFile(sessionPartId, SPAN_SNAPSHOTS_FILE_NAME) != null }
            ?.filter { includeSessionSpan || !isSessionSpan(it) }
            ?.map { it.name }

    private fun spanSnapshotsOnDisk(sessionPartId: String): List<SpanProto> =
        partFile(sessionPartId, SPAN_SNAPSHOTS_FILE_NAME)
            ?.inputStream()
            ?.use(SpanCollection.ADAPTER::decode)
            ?.spans
            .orEmpty()

    private fun completedSpanNamesIn(sessionPartId: String): List<String?> {
        drain()
        return completedSpanNamesOnDisk(sessionPartId)
    }

    private fun completedSpanNamesOnDisk(sessionPartId: String): List<String?> =
        completedSpansOnDisk(sessionPartId).map { it.name }

    private fun snapshotSessionSpanIdsIn(sessionPartId: String): List<String?> {
        drain()
        return spanSnapshotsOnDisk(sessionPartId).filter(::isSessionSpan).map { it.span_id }
    }

    private fun completedSessionSpansIn(sessionPartId: String): List<SpanProto> {
        drain()
        return completedSpansOnDisk(sessionPartId).filter(::isSessionSpan)
    }

    private fun completedSpansOnDisk(sessionPartId: String): List<SpanProto> {
        val bytes = partFile(sessionPartId, COMPLETED_SPANS_FILE_NAME)?.readBytes() ?: return emptyList()
        return SpanCollection.ADAPTER.decode(bytes).spans
    }

    private fun partFile(sessionPartId: String, fileName: String): File? {
        val directory = partDirs().single { it.sessionPartId == sessionPartId }
        return File(File(sessionsDir, directory.dirName), fileName).takeIf(File::isFile)
    }

    private fun stateRecorder(processIdentifier: () -> String) =
        StateRecorder(clock, processIdentifier, telemetryService, null, GLOBAL_CHANGE_LIMIT)

    private fun journalRecords(sessionPartId: String): List<StateJournalRecordProto> =
        checkNotNull(partFile(sessionPartId, STATE_JOURNAL_FILE_NAME)).inputStream()
            .use(StateJournalProto.ADAPTER::decode).records

    private fun assertSdkErrors(vararg expected: String) {
        assertEquals(expected.sorted(), errorHandler.sdkErrorMessages.map { it.msg }.sorted())
    }

    private fun assertNoSdkErrors() {
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }
}
