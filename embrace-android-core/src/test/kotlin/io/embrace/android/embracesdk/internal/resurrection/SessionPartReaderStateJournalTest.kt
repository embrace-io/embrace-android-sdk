package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeCachedLogEnvelopeStore
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeIntakeService
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeNativeCrashService
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeResult
import io.embrace.android.embracesdk.internal.envelope.session.SESSION_ENVELOPE_TYPE
import io.embrace.android.embracesdk.internal.envelope.session.SESSION_ENVELOPE_VERSION
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadataWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectoryStore
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTracker
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

internal class SessionPartReaderStateJournalTest {

    private companion object {
        private const val PROCESS_ID = "cccccccccccccccccccccccccccccccc"
        private const val DEAD_PROCESS_ID = "dddddddddddddddddddddddddddddddd"
        private const val PART_ID = "0123456789ABCDEF0123456789ABCDEF"
        private const val START_MS = 1_726_739_283_136L
        private const val WAIT_SECONDS = 10L
        private const val UNREAD = "state_journal_unread"

        private val partDirectory = SessionPartDirectory(
            timestamp = FakeClock.DEFAULT_FAKE_CURRENT_TIME,
            uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            sessionPartId = PART_ID,
        )

        private fun sessionSpan(processIdentifier: String, sessionPartId: String? = PART_ID, ended: Boolean = true) = Span(
            traceId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
            spanId = "aaaaaaaaaaaaaaa1",
            name = "emb-session",
            startTimeNanos = START_MS * 1_000_000,
            endTimeNanos = if (ended) (START_MS + 1000) * 1_000_000 else null,
            status = Span.Status.UNSET,
            events = emptyList(),
            attributes = listOfNotNull(
                Attribute(key = "emb.type", data = "ux.session"),
                Attribute(key = EmbSessionAttributes.EMB_PROCESS_IDENTIFIER, data = processIdentifier),
                sessionPartId?.let { Attribute(key = EmbSessionAttributes.EMB_SESSION_PART_ID, data = it) },
                Attribute(key = EmbSessionAttributes.EMB_USER_SESSION_ID, data = partDirectory.userSessionId),
            ),
            links = emptyList(),
        )

        private val opening = StateJournalRecord.Opening(
            "test-process",
            0,
            START_MS,
            listOf(StateEntry("network", "wifi", false)),
            emptyMap(),
        )

        private fun change(seq: Long) = StateJournalRecord.Change(seq, START_MS + seq, "network", "cell$seq", false, emptyMap())
    }

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var journalExecutor: ScheduledExecutorService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var directoryStore: SessionPartDirectoryStore
    private lateinit var intakeService: FakeIntakeService
    private lateinit var nativeCrashService: FakeNativeCrashService
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var cachedLogEnvelopeStore: FakeCachedLogEnvelopeStore

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions_split")
        clock = FakeClock()
        executor = BlockingScheduledExecutorService(clock, true)
        journalExecutor = Executors.newSingleThreadScheduledExecutor()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        directoryStore = SessionPartDirectoryStore(lazy { sessionsDir }, BackgroundWorker(executor), clock, errorHandler)
        intakeService = FakeIntakeService()
        nativeCrashService = FakeNativeCrashService()
        telemetryService = FakeInternalTelemetryService()
        cachedLogEnvelopeStore = FakeCachedLogEnvelopeStore()
    }

    @After
    fun tearDown() {
        journalExecutor.shutdownNow()
    }

    @Test
    fun `a live part's payload ends with its change log span`() {
        persist(sessionSpan(PROCESS_ID))
        writeJournal(opening, change(1), change(2), StateJournalRecord.Close(2, 0, emptyList(), null))

        createReader().readPersistedSessionParts()

        val spans = deliveredSpans()
        val changeLog = spans.last()
        assertEquals("emb-states", changeLog.name)
        assertEquals(Span.Status.UNSET, changeLog.status)
        assertEquals(listOf("emb-state-network", "emb-state-network"), changeLog.events?.map { it.name })
        assertEquals(sessionSpan(PROCESS_ID).startTimeNanos, changeLog.startTimeNanos)
        assertEquals(sessionSpan(PROCESS_ID).endTimeNanos, changeLog.endTimeNanos)
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    @Test
    fun `a dead part is completed from its journal and its crash stamped from it`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        val running = sessionSpan(
            DEAD_PROCESS_ID,
        ).copy(spanId = "aaaaaaaaaaaaaaa2", name = "work", attributes = listOf(Attribute("emb.type", "perf")))
        persist(
            sessionSpan(DEAD_PROCESS_ID, ended = false),
            asSnapshot = true,
            otherSnapshots = listOf(running.copy(endTimeNanos = null)),
        )
        writeJournal(opening, change(1), change(2))

        createReader().readPersistedSessionParts(performingResurrection = true)

        val spans = deliveredSpans()
        val changeLog = spans.last()
        val sessionPartSpan = spans.single { it.name == "emb-session" }
        assertEquals("emb-states", changeLog.name)
        assertEquals(Span.Status.ERROR, changeLog.status)
        assertEquals("true", changeLog.attributes?.findAttributeValue("emb.app.state.truncated"))
        assertEquals(sessionPartSpan.endTimeNanos, changeLog.endTimeNanos)
        assertEquals("2", sessionPartSpan.attributes?.findAttributeValue("emb.app.state.end_seq"))
        assertEquals("2", spans.single { it.name == "work" }.attributes?.findAttributeValue("emb.app.state.end_seq"))
        assertEquals(2L, nativeCrashService.stateStampsSent.single()?.snapshot?.seq)
    }

    @Test
    fun `a retried part gets an identical change log`() {
        persist(sessionSpan(PROCESS_ID))
        writeJournal(opening, change(1), StateJournalRecord.Close(1, 0, emptyList(), null))
        intakeService.pendingResults.add(IntakeResult.RETRYABLE_FAILURE)
        val reader = createReader()

        reader.readPersistedSessionParts()
        reader.readPersistedSessionParts()

        val (first, second) = intakeService.intakeList.map { it.envelope.data as SessionPartPayload }
        assertEquals(first.spans?.last(), second.spans?.last())
    }

    @Test
    fun `journals are ignored when this launch does not read them`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        persist(sessionSpan(DEAD_PROCESS_ID, ended = false), asSnapshot = true)
        writeJournal(opening, change(1))

        createReader(readStateJournals = false).readPersistedSessionParts(performingResurrection = true)

        val spans = deliveredSpans()
        assertTrue(spans.none { it.name == "emb-states" })
        assertTrue(spans.none { it.attributes?.findAttributeValue("emb.app.state.end_seq") != null })
        assertEquals(listOf(null), nativeCrashService.stateStampsSent)
    }

    @Test
    fun `an unusable journal is counted on the first read only`() {
        persist(sessionSpan(PROCESS_ID))
        journalFile().writeBytes(byteArrayOf(0x08, 0x02))
        intakeService.pendingResults.add(IntakeResult.RETRYABLE_FAILURE)
        val reader = createReader()

        reader.readPersistedSessionParts()
        reader.readPersistedSessionParts()

        assertEquals(listOf(UNREAD to AppliedLimitType.DROP), telemetryService.appliedLimits)
        assertTrue(deliveredSpans().none { it.name == "emb-states" })
    }

    @Test
    fun `an unusable journal is not counted when the session span has no part id`() {
        persist(sessionSpan(PROCESS_ID, sessionPartId = null))
        journalFile().writeBytes(byteArrayOf(0x08, 0x02))

        createReader().readPersistedSessionParts()

        assertTrue(telemetryService.appliedLimits.isEmpty())
        assertTrue(deliveredSpans().none { it.name == "emb-states" })
    }

    @Test
    fun `an unusable journal is not counted when the session span has no start time`() {
        persist(sessionSpan(PROCESS_ID).copy(startTimeNanos = null))
        journalFile().writeBytes(byteArrayOf(0x08, 0x02))

        createReader().readPersistedSessionParts()

        assertTrue(telemetryService.appliedLimits.isEmpty())
        assertTrue(deliveredSpans().none { it.name == "emb-states" })
    }

    @Test
    fun `a span-less part whose journal records no process sends no crash of its own and is deleted`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        persist(sessionSpan(DEAD_PROCESS_ID).copy(name = "work", attributes = listOf(Attribute("emb.type", "perf"))))
        writeJournal(StateJournalRecord.Opening("", 0, START_MS, opening.entries, emptyMap()), change(1))

        createReader().readPersistedSessionParts(performingResurrection = true)

        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(listOf(nativeCrash()), nativeCrashService.getNativeCrashes())
        assertTrue(directoryStore.storedDirectories().isEmpty())
    }

    @Test
    fun `a span-less part whose journal records no process is the running process's after the pass at launch`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        persist(sessionSpan(DEAD_PROCESS_ID).copy(name = "work", attributes = listOf(Attribute("emb.type", "perf"))))
        writeJournal(StateJournalRecord.Opening("", 0, START_MS, opening.entries, emptyMap()), change(1))

        createReader().readPersistedSessionParts(performingResurrection = false)

        assertEquals(1, intakeService.intakeList.size)
        assertTrue(deliveredSpans().none { it.name == "emb-states" })
        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertTrue(telemetryService.appliedLimits.isEmpty())
    }

    @Test
    fun `a dead part without a session span sends its stamped crash and is deleted`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        persist(sessionSpan(DEAD_PROCESS_ID).copy(name = "work", attributes = listOf(Attribute("emb.type", "perf"))))
        writeJournal(opening, change(1))

        // the journal names a process other than this one, so the part is dead in any pass, not only the one at launch
        createReader().readPersistedSessionParts(performingResurrection = false)

        assertTrue(intakeService.intakeList.isEmpty())
        val (crash, sentValues) = nativeCrashService.nativeCrashesSent.single()
        assertEquals(nativeCrash(), crash)
        // the dead process from the journal, the background, and the ids the folder's name holds, with nothing from a span
        assertEquals(setOf(opening.processIdentifier, "background", PART_ID, partDirectory.userSessionId), sentValues.keys)
        assertEquals(1L, nativeCrashService.stateStampsSent.single()?.snapshot?.seq)
        // the crash's envelope takes the resource and metadata the dead part's folder kept
        val crashEnvelope = cachedLogEnvelopeStore.createdEnvelopes.single()
        assertEquals("1.0.0", crashEnvelope.resource?.appVersion)
        assertEquals("fake-user", crashEnvelope.metadata?.username)
        assertTrue(nativeCrashService.getNativeCrashes().isEmpty())
        assertTrue(directoryStore.storedDirectories().isEmpty())
    }

    @Test
    fun `a part without a session span whose journal names this process is delivered as it is`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        persist(sessionSpan(PROCESS_ID).copy(name = "work", attributes = listOf(Attribute("emb.type", "perf"))))
        writeJournal(StateJournalRecord.Opening(PROCESS_ID, 0, START_MS, opening.entries, emptyMap()), change(1))

        createReader().readPersistedSessionParts(performingResurrection = true)

        assertTrue(deliveredSpans().none { it.name == "emb-states" })
        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertTrue(telemetryService.appliedLimits.isEmpty())
    }

    @Test
    fun `a part without a session span or a usable journal leaves its crash to the pass for crashes with no session`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        persist(sessionSpan(DEAD_PROCESS_ID).copy(name = "work", attributes = listOf(Attribute("emb.type", "perf"))))
        journalFile().writeBytes(byteArrayOf(0x08, 0x02))

        createReader().readPersistedSessionParts(performingResurrection = true)

        assertTrue(intakeService.intakeList.isEmpty())
        assertTrue(directoryStore.storedDirectories().isEmpty())
        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(listOf(nativeCrash()), nativeCrashService.getNativeCrashes())
        assertEquals(listOf(UNREAD to AppliedLimitType.DROP), telemetryService.appliedLimits)
    }

    @Test
    fun `a part without a session span or a usable journal is taken for the running process's after the pass at launch`() {
        persist(sessionSpan(DEAD_PROCESS_ID).copy(name = "work", attributes = listOf(Attribute("emb.type", "perf"))))
        journalFile().writeBytes(byteArrayOf(0x08, 0x02))

        createReader().readPersistedSessionParts(performingResurrection = false)

        assertEquals(1, intakeService.intakeList.size)
        assertTrue(deliveredSpans().none { it.name == "emb-states" })
    }

    @Test
    fun `a dead part with a completed session span beside one in progress sends its crash with the completed one`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        val inProgress = sessionSpan(DEAD_PROCESS_ID, ended = false).copy(spanId = "aaaaaaaaaaaaaaa2")
        persist(sessionSpan(DEAD_PROCESS_ID))
        persistSnapshots(inProgress)
        writeJournal(opening, change(1))

        createReader().readPersistedSessionParts(performingResurrection = true)

        assertTrue(intakeService.intakeList.isEmpty())
        val (crash, sentValues) = nativeCrashService.nativeCrashesSent.single()
        assertEquals(nativeCrash(), crash)
        assertTrue(DEAD_PROCESS_ID in sentValues.keys)
        assertEquals(1L, nativeCrashService.stateStampsSent.single()?.snapshot?.seq)
        assertTrue(directoryStore.storedDirectories().isEmpty())
    }

    @Test
    fun `a dead part with a completed and an in-progress session span and an unusable journal keeps its crash for the sessionless pass`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        val inProgress = sessionSpan(DEAD_PROCESS_ID, ended = false).copy(spanId = "aaaaaaaaaaaaaaa2")
        persist(sessionSpan(DEAD_PROCESS_ID))
        persistSnapshots(inProgress)
        journalFile().writeBytes(byteArrayOf(0x08, 0x02))

        createReader().readPersistedSessionParts(performingResurrection = true)

        assertTrue(intakeService.intakeList.isEmpty())
        assertTrue(directoryStore.storedDirectories().isEmpty())
        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(listOf(nativeCrash()), nativeCrashService.getNativeCrashes())
        assertEquals(listOf(UNREAD to AppliedLimitType.DROP), telemetryService.appliedLimits)
    }

    @Test
    fun `a part without a journal is delivered unchanged`() {
        persist(sessionSpan(PROCESS_ID))

        createReader().readPersistedSessionParts()

        assertEquals(listOf(sessionSpan(PROCESS_ID)), deliveredSpans())
        assertTrue(telemetryService.appliedLimits.isEmpty())
    }

    private fun createReader(readStateJournals: Boolean = true) = SessionPartReader(
        sessionsDir = lazy { sessionsDir },
        directoryStore = directoryStore,
        reconstructionService = SessionReconstructionService(lazy { sessionsDir }, errorHandler, readStateJournals),
        intakeService = intakeService,
        writeTracker = SessionPartWriteTracker(),
        deadPartResurrector = MultiFileDeadPartResurrector(
            resurrector = SessionPartResurrector(cachedLogEnvelopeStore),
            nativeCrashServiceProvider = { nativeCrashService },
            restoreDecisionProvider = { null },
            readsStateJournals = readStateJournals,
        ),
        processIdProvider = { PROCESS_ID },
        configService = FakeConfigService(
            config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) }),
        ),
        errorHandler = errorHandler,
        telemetryService = telemetryService,
    )

    private fun target() = SessionPartWriteTarget(lazy { sessionsDir }, clock) { partDirectory }

    private fun persist(span: Span, asSnapshot: Boolean = false, otherSnapshots: List<Span> = emptyList()) {
        directoryStore.create(partDirectory)
        executor.runCurrentlyBlocked()
        val target = target()
        SessionMetadataWriter(
            target = target,
            metadataSource = { EnvelopeMetadata(username = "fake-user") },
            resourceSource = { EnvelopeResource(appVersion = "1.0.0") },
            envelopeVersion = SESSION_ENVELOPE_VERSION,
            envelopeType = SESSION_ENVELOPE_TYPE,
            sharedLibSymbolMappingSource = { null },
            errorHandler = errorHandler,
        ).write()
        if (asSnapshot) {
            SpanSnapshotsWriter(target, errorHandler).write(listOf(span) + otherSnapshots)
        } else {
            CompletedSpansWriter(target, errorHandler).write(listOf(span))
        }
    }

    private fun persistSnapshots(vararg spans: Span) {
        SpanSnapshotsWriter(target(), errorHandler).write(spans.toList())
    }

    private fun writeJournal(vararg records: StateJournalRecord) {
        val writer =
            StateJournalWriter(target(), BackgroundWorker(journalExecutor), errorHandler, telemetryService)
        records.forEach { writer.handOver(it) }
        journalExecutor.submit { writer.close() }.get(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    private fun journalFile() = File(File(sessionsDir, partDirectory.dirName), "state_journal.pb")

    @Suppress("UNCHECKED_CAST")
    private fun deliveredSpans(): List<Span> =
        (intakeService.intakeList.last().envelope as Envelope<SessionPartPayload>).data.spans.orEmpty()

    private fun nativeCrash() = NativeCrashData(
        nativeCrashId = "crash-id",
        sessionPartId = PART_ID,
        userSessionId = partDirectory.userSessionId,
        timestamp = FakeClock.DEFAULT_FAKE_CURRENT_TIME,
        crash = "crash",
        symbols = null,
    )
}
