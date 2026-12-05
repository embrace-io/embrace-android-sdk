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
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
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
import io.embrace.android.embracesdk.internal.session.persistence.state.StateChangeLogBuilder
import io.embrace.android.embracesdk.internal.session.persistence.state.StateChangeLogBuilderImpl
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalContents
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalReader
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalWriter
import io.embrace.android.embracesdk.internal.session.state.PartStateJournals
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.internal.state.snapshot.DeadProcessStamp
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * What the reader of stored session parts makes of the journal of state changes each part holds.
 */
internal class SessionPartReaderStateJournalTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var telemetry: FakeInternalTelemetryService
    private lateinit var directoryStore: SessionPartDirectoryStore
    private lateinit var intakeService: FakeIntakeService
    private lateinit var nativeCrashService: FakeNativeCrashService
    private lateinit var cachedLogEnvelopeStore: FakeCachedLogEnvelopeStore

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions_split")
        clock = FakeClock()
        executor = BlockingScheduledExecutorService(clock, true)
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        telemetry = FakeInternalTelemetryService()
        directoryStore = SessionPartDirectoryStore(lazy { sessionsDir }, BackgroundWorker(executor), clock, errorHandler)
        intakeService = FakeIntakeService()
        nativeCrashService = FakeNativeCrashService()
        cachedLogEnvelopeStore = FakeCachedLogEnvelopeStore()
    }

    @Test
    fun `a part ended by this process goes out with the change log as its final span`() {
        persist(completed = listOf(span("other"), sessionSpan(processIdentifier = OWN_PROCESS)))
        journal(opening(OWN_PROCESS), change(1), close(1))

        createReader().readPersistedSessionParts()

        val spans = deliveredSpans()
        assertEquals(listOf("other", "emb-session", StateAttributes.CHANGE_LOG_SPAN_NAME), spans.map(Span::name))
        with(spans.last()) {
            assertEquals(Span.Status.UNSET, status)
            assertEquals(listOf(StateAttributes.CHANGE_EVENT_NAME_PREFIX + "network"), events?.map { it.name })
            assertNull(attribute(StateAttributes.TRUNCATED))
        }
        assertTrue(telemetry.appliedLimits.isEmpty())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a part lacking a journal goes out unchanged and nothing is counted`() {
        persist(completed = listOf(sessionSpan(processIdentifier = OWN_PROCESS)))

        createReader().readPersistedSessionParts()

        assertEquals(listOf("emb-session"), deliveredSpans().map(Span::name))
        assertTrue(telemetry.appliedLimits.isEmpty())
    }

    @Test
    fun `a launch that does not journal state leaves an earlier launch's journal unread and removes it with the part`() {
        persist(snapshots = listOf(sessionSpan(endTimeNanos = null), span("running", endTimeNanos = null)))
        journal(opening(DEAD_PROCESS), change(1))

        createReader(journaled = false).readPersistedSessionParts()

        val spans = deliveredSpans()
        assertEquals(setOf("emb-session", "running"), spans.map(Span::name).toSet())
        assertTrue(spans.none { it.attribute(StateAttributes.END_SEQUENCE) != null })
        assertFalse(File(sessionsDir, partDirectory.dirName).exists())
        assertTrue(telemetry.appliedLimits.isEmpty())
    }

    @Test
    fun `a dead part's change log is flagged as incomplete and comes last among its spans`() {
        persist(completed = listOf(span("ended")), snapshots = listOf(sessionSpan(endTimeNanos = null)))
        journal(opening(DEAD_PROCESS), change(1), change(2, text = "none"))

        createReader().readPersistedSessionParts()

        val spans = deliveredSpans()
        assertEquals(StateAttributes.CHANGE_LOG_SPAN_NAME, spans.last().name)
        with(spans.last()) {
            assertEquals(Span.Status.ERROR, status)
            assertEquals("true", attribute(StateAttributes.TRUNCATED))
            assertEquals(2, events?.size)
            // it ends when the part's own span is taken to have ended
            assertEquals(spans.single { it.name == "emb-session" }.endTimeNanos, endTimeNanos)
        }
    }

    @Test
    fun `each span still open when its process died ends at the journal's latest change`() {
        persist(
            completed = listOf(span("ended", stateNumber = 1)),
            snapshots = listOf(
                sessionSpan(endTimeNanos = null),
                span("started-before-any-change", endTimeNanos = null),
                span("started-at-first-change", endTimeNanos = null, stateNumber = 1),
                span("started-at-last-change", endTimeNanos = null, stateNumber = 3),
                span("started-after-last-listed-change", endTimeNanos = null, stateNumber = 4),
            ),
        )
        journal(opening(DEAD_PROCESS), change(1), change(2), change(3))

        createReader().readPersistedSessionParts()

        val endNumbers = deliveredSpans().associate { it.name to it.attribute(StateAttributes.END_SEQUENCE) }
        assertEquals(
            mapOf(
                "ended" to null,
                "emb-session" to "3",
                "started-before-any-change" to "3",
                "started-at-first-change" to "3",
                "started-at-last-change" to null,
                "started-after-last-listed-change" to null,
                StateAttributes.CHANGE_LOG_SPAN_NAME to null,
            ),
            endNumbers,
        )
    }

    @Test
    fun `no end number is given to spans when the journal holds no change`() {
        persist(snapshots = listOf(sessionSpan(endTimeNanos = null), span("running", endTimeNanos = null)))
        journal(opening(DEAD_PROCESS))

        createReader().readPersistedSessionParts()

        assertTrue(deliveredSpans().none { it.attribute(StateAttributes.END_SEQUENCE) != null })
    }

    @Test
    fun `the native crash of a dead part is stamped with the last value listed for each state`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        persist(snapshots = listOf(sessionSpan(endTimeNanos = null)))
        journal(
            opening(DEAD_PROCESS, sequence = 2, values = mapOf("network" to value("wifi"), "screen" to value("home"))),
            change(3, name = "screen", text = "cart"),
            change(4, name = "power", text = "low"),
            limit("screen", limit = 1, sequence = 5),
        )

        createReader().readPersistedSessionParts()

        val stamp = nativeCrashService.sentStateStamps.single()
        assertEquals(5L, stamp.snapshot.sequence)
        assertEquals("network=wifi;screen=cart;power=low", stamp.snapshot.packed())
        assertEquals(setOf("screen"), stamp.staleNames)
        assertEquals(DEAD_PROCESS, nativeCrashService.sentMetadata.single()[EmbSessionAttributes.EMB_PROCESS_IDENTIFIER])
    }

    @Test
    fun `without a journal for its part, the native crash of a dead part has no state on it`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        persist(snapshots = listOf(sessionSpan(endTimeNanos = null)))

        createReader().readPersistedSessionParts()

        assertTrue(nativeCrashService.sentStateStamps.single().snapshot.isEmpty())
    }

    @Test
    fun `the opening record's process id is used when the session span has none`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        persist(snapshots = listOf(sessionSpan(processIdentifier = "", endTimeNanos = null)))
        journal(opening(DEAD_PROCESS), change(1))

        // not the startup pass over stored parts: the journal alone says the part is dead
        createReader().readPersistedSessionParts(performingResurrection = false)

        val intake = intakeService.intakeList.single()
        assertEquals(DEAD_PROCESS, intake.metadata.processIdentifier)
        assertEquals(DEAD_PROCESS, nativeCrashService.sentMetadata.single()[EmbSessionAttributes.EMB_PROCESS_IDENTIFIER])
        val spans = deliveredSpans()
        // the part's own span goes out untouched, and the change log copies only what that span carries
        assertEquals("", spans.single { it.name == "emb-session" }.attribute(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER))
        assertNull(spans.last().attribute(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER))
        assertEquals(Span.Status.ERROR, spans.single { it.name == "emb-session" }.status)
    }

    @Test
    fun `a part whose span and journal name no process is dead only for the pass a launch starts with`() {
        persist(snapshots = listOf(sessionSpan(processIdentifier = null, endTimeNanos = null)))
        journal(opening(processIdentifier = ""), change(1))

        createReader().readPersistedSessionParts(performingResurrection = false)

        // taken for this process's own part: delivered as it is, its span still running
        val envelope = deliveredEnvelope()
        assertEquals(listOf("emb-session"), envelope.data.spanSnapshots?.map(Span::name))
    }

    @Test
    fun `the crash of a dead part that names no process says nothing of which process crashed`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        persist(snapshots = listOf(sessionSpan(processIdentifier = null, endTimeNanos = null)))
        journal(opening(processIdentifier = "", values = mapOf("network" to value("wifi"))))

        createReader().readPersistedSessionParts(performingResurrection = true)

        assertFalse(nativeCrashService.sentMetadata.single().containsKey(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER))
        assertEquals("network=wifi", nativeCrashService.sentStateStamps.single().snapshot.packed())
        // the stored payload is still filed under the process that reads it, as it is where state is not journaled
        assertEquals(OWN_PROCESS, intakeService.intakeList.single().metadata.processIdentifier)
    }

    @Test
    fun `where state is not journaled the crash of a part that names no process names the launch that reads it`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        persist(snapshots = listOf(sessionSpan(processIdentifier = null, endTimeNanos = null)))

        createReader(journaled = false).readPersistedSessionParts(performingResurrection = true)

        assertEquals(OWN_PROCESS, nativeCrashService.sentMetadata.single()[EmbSessionAttributes.EMB_PROCESS_IDENTIFIER])
    }

    @Test
    fun `a dead part lacking its session span is not delivered and its crash is sent from what its journal and folder say`() {
        val crash = nativeCrash()
        nativeCrashService.addNativeCrashData(crash)
        persist(completed = listOf(span("ended")))
        journal(opening(DEAD_PROCESS, values = mapOf("network" to value("wifi"))), change(1, text = "none"))

        // in any pass: the journal says whose part it is
        createReader().readPersistedSessionParts(performingResurrection = false)

        assertTrue(intakeService.intakeList.isEmpty())
        assertFalse(File(sessionsDir, partDirectory.dirName).exists())
        assertEquals(listOf(crash), nativeCrashService.nativeCrashesSent.map { it.first })
        assertTrue(nativeCrashService.getNativeCrashes().isEmpty())
        assertEquals(
            mapOf(
                EmbSessionAttributes.EMB_SESSION_PART_ID to partDirectory.sessionPartId,
                EmbSessionAttributes.EMB_USER_SESSION_ID to partDirectory.userSessionId,
                EmbSessionAttributes.EMB_PROCESS_IDENTIFIER to DEAD_PROCESS,
                EmbSessionAttributes.EMB_STATE to "background",
            ),
            nativeCrashService.sentMetadata.single(),
        )
        assertEquals("network=none", nativeCrashService.sentStateStamps.single().snapshot.packed())
        // the crash's envelope is made from what the dead part's folder holds
        assertEquals("1.0.0", cachedLogEnvelopeStore.createdEnvelopes.single().resource?.appVersion)
    }

    @Test
    fun `a spanless part written by the current process is passed through untouched`() {
        persist(completed = listOf(span("ended")))
        journal(opening(OWN_PROCESS), change(1), close(1))

        createReader().readPersistedSessionParts(performingResurrection = true)

        assertEquals(listOf("ended"), deliveredSpans().map(Span::name))
        assertTrue(telemetry.appliedLimits.isEmpty())
    }

    @Test
    fun `a part with no span whose journal names no process has its journal counted as unread and its crash left for later`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        persist(completed = listOf(span("ended")))
        journal(opening(processIdentifier = ""), change(1))

        createReader().readPersistedSessionParts(performingResurrection = true)

        assertTrue(intakeService.intakeList.isEmpty())
        assertFalse(File(sessionsDir, partDirectory.dirName).exists())
        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(1, nativeCrashService.getNativeCrashes().size)
        assertEquals(listOf(StateCount.JOURNAL_UNREAD.telemetryName), telemetry.appliedLimits.map { it.first })
    }

    @Test
    fun `a dead part with no span and no journal has its crash left for later`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        persist(completed = listOf(span("ended")))

        createReader().readPersistedSessionParts(performingResurrection = true)

        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(1, nativeCrashService.getNativeCrashes().size)
        assertTrue(telemetry.appliedLimits.isEmpty())
    }

    @Test
    fun `a dead part holding two session spans is not delivered and its crash is still stamped from its journal`() {
        val crash = nativeCrash()
        nativeCrashService.addNativeCrashData(crash)
        persist(
            completed = listOf(sessionSpan()),
            snapshots = listOf(sessionSpan(endTimeNanos = null).copy(spanId = "aaaaaaaaaaaaaaa2")),
        )
        journal(opening(DEAD_PROCESS, values = mapOf("network" to value("wifi"))))

        createReader().readPersistedSessionParts()

        assertTrue(intakeService.intakeList.isEmpty())
        assertFalse(File(sessionsDir, partDirectory.dirName).exists())
        assertEquals(listOf(crash), nativeCrashService.nativeCrashesSent.map { it.first })
        assertEquals("network=wifi", nativeCrashService.sentStateStamps.single().snapshot.packed())
        assertTrue(nativeCrashService.getNativeCrashes().isEmpty())
    }

    @Test
    fun `a dead part holding two session spans and no journal has its crash left for later`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        persist(
            completed = listOf(sessionSpan()),
            snapshots = listOf(sessionSpan(endTimeNanos = null).copy(spanId = "aaaaaaaaaaaaaaa2")),
        )

        createReader().readPersistedSessionParts()

        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(1, nativeCrashService.getNativeCrashes().size)
    }

    @Test
    fun `blank part ids are excluded from crash matching when the journal is on`() {
        nativeCrashService.addNativeCrashData(nativeCrash(sessionPartId = ""))
        persist(snapshots = listOf(sessionSpan(sessionPartId = "", endTimeNanos = null)))
        journal(opening(DEAD_PROCESS), change(1))

        createReader().readPersistedSessionParts()

        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        // the part goes out without a change log, since nothing names it, and its running spans still end
        val spans = deliveredSpans()
        assertEquals(listOf("emb-session"), spans.map(Span::name))
        assertEquals("1", spans.single().attribute(StateAttributes.END_SEQUENCE))
    }

    @Test
    fun `re-reading a part does not count its unusable journal again`() {
        persist(completed = listOf(sessionSpan(processIdentifier = OWN_PROCESS)))
        journalFile().writeBytes(byteArrayOf(0x08, 0x07))
        intakeService.pendingResults.add(IntakeResult.RETRYABLE_FAILURE)
        val reader = createReader()

        reader.readPersistedSessionParts()
        reader.readPersistedSessionParts()

        assertEquals(2, intakeService.intakeList.size)
        assertEquals(listOf("emb-session"), deliveredSpans().map(Span::name))
        assertEquals(listOf(StateCount.JOURNAL_UNREAD.telemetryName), telemetry.appliedLimits.map { it.first })
    }

    @Test
    fun `a read fault past the journal's first record is counted and what came before the fault is used`() {
        persist(snapshots = listOf(sessionSpan(endTimeNanos = null)))
        journal(opening(DEAD_PROCESS), change(1))
        journalFile().appendBytes(byteArrayOf(0x00, 0x00))

        createReader().readPersistedSessionParts()

        val spans = deliveredSpans()
        assertEquals(1, spans.last().events?.size)
        assertEquals("true", spans.last().attribute(StateAttributes.TRUNCATED))
        assertEquals(listOf(StateCount.JOURNAL_UNREAD.telemetryName), telemetry.appliedLimits.map { it.first })
    }

    @Test
    fun `no count is made when the part's span cannot carry a change log`() {
        persist(snapshots = listOf(sessionSpan(sessionPartId = null, endTimeNanos = null)))
        journalFile().writeBytes(byteArrayOf(0x08, 0x07))

        createReader().readPersistedSessionParts()

        assertEquals(listOf("emb-session"), deliveredSpans().map(Span::name))
        assertTrue(telemetry.appliedLimits.isEmpty())
    }

    @Test
    fun `a failure to build the change log is counted and reported once and the journal is still used`() {
        nativeCrashService.addNativeCrashData(nativeCrash())
        persist(snapshots = listOf(sessionSpan(endTimeNanos = null), span("running", endTimeNanos = null)))
        journal(opening(DEAD_PROCESS, values = mapOf("network" to value("wifi"))), change(1))
        intakeService.pendingResults.add(IntakeResult.RETRYABLE_FAILURE)
        val reader = createReader(changeLogBuilder = FailingChangeLogBuilder())

        reader.readPersistedSessionParts()
        reader.readPersistedSessionParts()

        val spans = deliveredSpans()
        assertTrue(spans.none { it.name == StateAttributes.CHANGE_LOG_SPAN_NAME })
        assertEquals("1", spans.single { it.name == "running" }.attribute(StateAttributes.END_SEQUENCE))
        assertEquals("network=wifi", nativeCrashService.sentStateStamps.single().snapshot.packed())
        assertEquals(listOf(StateCount.JOURNAL_UNREAD.telemetryName), telemetry.appliedLimits.map { it.first })
        assertEquals(
            1,
            errorHandler.sdkErrorMessages.count { it.msg == SdkErrorType.StateChangeLogBuildFail.toString() },
        )
    }

    private class FailingChangeLogBuilder : StateChangeLogBuilder {
        private val real = StateChangeLogBuilderImpl()

        override fun build(contents: StateJournalContents, sessionPartSpan: Span): Span? = error("cannot be built")

        override fun canBuildFor(sessionPartSpan: Span): Boolean = real.canBuildFor(sessionPartSpan)
    }

    private fun createReader(
        journaled: Boolean = true,
        changeLogBuilder: StateChangeLogBuilder = StateChangeLogBuilderImpl(),
    ) = SessionPartReader(
        sessionsDir = lazy { sessionsDir },
        directoryStore = directoryStore,
        reconstructionService = SessionReconstructionService(lazy { sessionsDir }, errorHandler),
        intakeService = intakeService,
        writeTracker = SessionPartWriteTracker(),
        deadPartResurrector = MultiFileDeadPartResurrector(
            resurrector = SessionPartResurrector(cachedLogEnvelopeStore),
            nativeCrashServiceProvider = { nativeCrashService },
            restoreDecisionProvider = { null },
        ),
        processIdProvider = { OWN_PROCESS },
        configService = FakeConfigService(
            config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) }),
        ),
        errorHandler = errorHandler,
        stateJournals = if (journaled) {
            PartStateJournals(
                sessionsDir = lazy { sessionsDir },
                reader = StateJournalReader(errorHandler),
                changeLogBuilder = changeLogBuilder,
                telemetry = telemetry,
                errorHandler = errorHandler,
            )
        } else {
            null
        },
    )

    private fun writeTarget() = SessionPartWriteTarget(lazy { sessionsDir }, clock) { partDirectory }

    private fun persist(completed: List<Span> = emptyList(), snapshots: List<Span> = emptyList()) {
        directoryStore.create(partDirectory)
        executor.runCurrentlyBlocked()
        val target = writeTarget()
        SessionMetadataWriter(
            target = target,
            metadataSource = { EnvelopeMetadata(username = "fake-user") },
            resourceSource = { EnvelopeResource(appVersion = "1.0.0") },
            envelopeVersion = SESSION_ENVELOPE_VERSION,
            envelopeType = SESSION_ENVELOPE_TYPE,
            sharedLibSymbolMappingSource = { null },
            errorHandler = errorHandler,
        ).write()
        if (completed.isNotEmpty()) {
            CompletedSpansWriter(target, errorHandler).write(completed)
        }
        if (snapshots.isNotEmpty()) {
            SpanSnapshotsWriter(target, errorHandler).write(snapshots)
        }
    }

    /**
     * Writes [records] to the part's journal with the writer the SDK uses.
     */
    private fun journal(vararg records: StateJournalRecord) {
        StateJournalWriter.create(writeTarget(), BackgroundWorker(executor), telemetry, errorHandler).use { writer ->
            records.forEach { writer.append(it, null) }
            executor.runCurrentlyBlocked()
        }
    }

    private fun journalFile() = File(File(sessionsDir, partDirectory.dirName), "state_journal.pb")

    @Suppress("UNCHECKED_CAST")
    private fun deliveredEnvelope(): Envelope<SessionPartPayload> =
        intakeService.intakeList.last().envelope as Envelope<SessionPartPayload>

    private fun deliveredSpans(): List<Span> = deliveredEnvelope().data.spans.orEmpty()

    private fun Span.attribute(key: String): String? = attributes?.findAttributeValue(key)

    private fun nativeCrash(sessionPartId: String = partDirectory.sessionPartId) = NativeCrashData(
        nativeCrashId = "crash-id",
        sessionPartId = sessionPartId,
        userSessionId = partDirectory.userSessionId,
        timestamp = FakeClock.DEFAULT_FAKE_CURRENT_TIME,
        crash = "crash",
        symbols = null,
    )

    private companion object {
        const val OWN_PROCESS = "cccccccccccccccccccccccccccccccc"
        const val DEAD_PROCESS = "dddddddddddddddddddddddddddddddd"
        const val PART_START_MS = 1726739283136L

        val partDirectory = SessionPartDirectory(
            timestamp = FakeClock.DEFAULT_FAKE_CURRENT_TIME,
            uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            sessionPartId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )

        fun sessionSpan(
            processIdentifier: String? = DEAD_PROCESS,
            sessionPartId: String? = partDirectory.sessionPartId,
            endTimeNanos: Long? = (PART_START_MS + 1000) * 1_000_000,
        ) = Span(
            traceId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
            spanId = "aaaaaaaaaaaaaaa1",
            name = "emb-session",
            startTimeNanos = PART_START_MS * 1_000_000,
            endTimeNanos = endTimeNanos,
            status = Span.Status.UNSET,
            events = emptyList(),
            attributes = listOfNotNull(
                Attribute(key = "emb.type", data = "ux.session"),
                processIdentifier?.let { Attribute(key = EmbSessionAttributes.EMB_PROCESS_IDENTIFIER, data = it) },
                sessionPartId?.let { Attribute(key = EmbSessionAttributes.EMB_SESSION_PART_ID, data = it) },
            ),
            links = emptyList(),
        )

        fun span(name: String, endTimeNanos: Long? = (PART_START_MS + 500) * 1_000_000, stateNumber: Long? = null) = Span(
            traceId = "7c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
            spanId = name.hashCode().toString(16).padStart(16, '0').takeLast(16),
            name = name,
            startTimeNanos = (PART_START_MS + 100) * 1_000_000,
            endTimeNanos = endTimeNanos,
            status = Span.Status.UNSET,
            events = emptyList(),
            attributes = listOfNotNull(
                stateNumber?.let { Attribute(key = StateAttributes.SEQUENCE, data = it.toString()) },
            ),
            links = emptyList(),
        )

        fun value(text: String): StateValue = StateValue.of(text, generated = false)

        fun opening(
            processIdentifier: String,
            sequence: Long = 0,
            values: Map<String, StateValue> = emptyMap(),
        ) = StateJournalRecord.Opening(
            processIdentifier = processIdentifier,
            snapshot = DeadProcessStamp.of(sequence, values, emptySet()).snapshot,
            partStartMs = PART_START_MS,
            notInSessionCounts = emptyList(),
        )

        fun change(sequence: Long, name: String = "network", text: String = "wifi") = StateJournalRecord.Change(
            sequence = sequence,
            timestampMs = PART_START_MS + sequence,
            name = name,
            value = value(text),
            attributes = emptyMap(),
        )

        fun limit(name: String?, limit: Int, sequence: Long) =
            StateJournalRecord.Limit(name, limit, sequence, PART_START_MS + sequence)

        fun close(lastSequence: Long) = StateJournalRecord.Close(
            lastSequence = lastSequence,
            refusedChanges = 0,
            globalLimit = null,
            tallies = emptyList(),
        )
    }
}
