package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeCachedLogEnvelopeStore
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeIntakeService
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeNativeCrashService
import io.embrace.android.embracesdk.fakes.createStateV2ConfigService
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeResult
import io.embrace.android.embracesdk.internal.delivery.storage.CachedLogEnvelopeStore.Companion.createNativeCrashEnvelopeMetadata
import io.embrace.android.embracesdk.internal.envelope.session.SESSION_ENVELOPE_TYPE
import io.embrace.android.embracesdk.internal.envelope.session.SESSION_ENVELOPE_VERSION
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.UserSessionRestoreDecision
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadataWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectoryStore
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTracker
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.state.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateTally
import io.embrace.android.embracesdk.internal.state.journal.StateValue
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

internal class SessionPartReaderStateJournalTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var directoryStore: SessionPartDirectoryStore
    private lateinit var intakeService: FakeIntakeService
    private lateinit var nativeCrashService: FakeNativeCrashService
    private lateinit var crashEnvelopes: FakeCachedLogEnvelopeStore

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions_split")
        clock = FakeClock()
        executor = BlockingScheduledExecutorService(clock, true)
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        telemetryService = FakeInternalTelemetryService()
        directoryStore = SessionPartDirectoryStore(lazy { sessionsDir }, BackgroundWorker(executor), clock, errorHandler)
        intakeService = FakeIntakeService()
        nativeCrashService = FakeNativeCrashService()
        crashEnvelopes = FakeCachedLogEnvelopeStore()
    }

    @Test
    fun `ended part is delivered with a trailing state span`() {
        persist(span = sessionSpan(processIdentifier = PROCESS_ID))
        writeJournal(opening(PROCESS_ID), change(41, "wan"), change(42, "none"), CLOSE)
        createReader().readPersistedSessionParts()

        val spans = deliveredSpans()
        assertEquals(listOf("emb-session", "emb-states"), spans.map { it.name })
        with(spans.last()) {
            assertEquals(Span.Status.UNSET, status)
            assertEquals(listOf("41", "42"), checkNotNull(events).map { it.attributes?.findAttributeValue("emb.app.state.seq") })
            assertEquals("wifi", attributes?.findAttributeValue("emb.app.state.initial_value.network"))
            assertNull(attributes?.findAttributeValue("emb.app.state.truncated"))
        }
        assertTrue(sessionsDir.list().isNullOrEmpty())
        assertNoCountsOrErrors()
    }

    @Test
    fun `dead part is delivered with a truncated state span and end sequence numbers`() {
        persist(
            span = otherSpan(),
            snapshots = listOf(
                sessionSpan().copy(endTimeNanos = null),
                snapshot("before-any-change", startSequence = null),
                snapshot("mid", startSequence = 41),
                snapshot("after-last-change", startSequence = 42),
            ),
        )
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"), change(42, "none"))
        createReader().readPersistedSessionParts(performingResurrection = true)

        val spans = deliveredSpans()
        assertEquals("emb-states", spans.last().name)
        with(spans.last()) {
            assertEquals(Span.Status.ERROR, status)
            assertEquals("true", attributes?.findAttributeValue("emb.app.state.truncated"))
            assertEquals("failure", attributes?.findAttributeValue("emb.error_code"))
            assertEquals(2, checkNotNull(events).size)
        }
        // open spans get the journal's maximum sequence as their end, unless they started at it
        assertEquals("42", spans.endSequenceOf("emb-session"))
        assertEquals("42", spans.endSequenceOf("before-any-change"))
        assertEquals("42", spans.endSequenceOf("mid"))
        assertNull(spans.endSequenceOf("after-last-change"))
        // completed spans are not modified
        assertNull(spans.endSequenceOf("other"))
        assertNoCountsOrErrors()
    }

    @Test
    fun `truncated final journal record keeps earlier records without errors`() {
        persist(span = sessionSpan())
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"), change(42, "none"))
        RandomAccessFile(journalFile(), "rw").use { it.setLength(it.length() - CUT_BYTES) }
        createReader().readPersistedSessionParts(performingResurrection = true)

        with(deliveredSpans().last()) {
            assertEquals("emb-states", name)
            assertEquals(listOf("41"), checkNotNull(events).map { it.attributes?.findAttributeValue("emb.app.state.seq") })
            assertEquals("true", attributes?.findAttributeValue("emb.app.state.truncated"))
        }
        assertNoCountsOrErrors()
    }

    @Test
    fun `end sequence number considers limit and close records`() {
        persist(span = sessionSpan(), snapshots = listOf(snapshot("running", startSequence = 42)))
        writeJournal(
            opening(DEAD_PROCESS_ID),
            change(41, "wan"),
            StateJournalRecord.LimitReached("network", 1, 44, 1_044),
            StateJournalRecord.Close(50, 6, null, listOf(StateTally("network", 6, 0, 1, StateValue("network", "none", false), 50))),
        )
        createReader().readPersistedSessionParts(performingResurrection = true)

        val spans = deliveredSpans()
        assertEquals("50", spans.endSequenceOf("running"))
        // the dead process got as far as recording its part's end, so the log is whole
        assertEquals(Span.Status.UNSET, spans.last().status)
    }

    @Test
    fun `journal at sequence zero yields no end sequence numbers`() {
        persist(span = sessionSpan(), snapshots = listOf(snapshot("running", startSequence = null)))
        writeJournal(StateJournalRecord.Opening(DEAD_PROCESS_ID, 0, 1_000, emptyList(), emptyList()))
        createReader().readPersistedSessionParts(performingResurrection = true)

        val spans = deliveredSpans()
        assertNull(spans.endSequenceOf("running"))
        assertEquals("emb-states", spans.last().name)
    }

    @Test
    fun `unsupported journal version is counted once across repeated reads`() {
        persist(span = sessionSpan(processIdentifier = PROCESS_ID, sessionPartId = PART.sessionPartId))
        journalFile().writeBytes(byteArrayOf(0x08, 0x63))
        intakeService.pendingResults.add(IntakeResult.RETRYABLE_FAILURE)
        val reader = createReader()
        reader.readPersistedSessionParts()
        reader.readPersistedSessionParts()

        assertEquals(2, intakeService.intakeList.size)
        assertEquals(listOf("emb-session"), deliveredSpans().map { it.name })
        assertEquals(listOf(StateCount.JOURNAL_UNREAD.telemetryName), telemetryService.appliedLimits.map { it.first })
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `corrupt first record is counted and reported`() {
        persist(span = sessionSpan(processIdentifier = PROCESS_ID))
        journalFile().writeBytes(byteArrayOf(0x08, 0x01, 0x12, 0x02, 0x7F, 0x7F))
        createReader().readPersistedSessionParts()

        assertEquals(listOf("emb-session"), deliveredSpans().map { it.name })
        assertEquals(listOf(StateCount.JOURNAL_UNREAD.telemetryName), telemetryService.appliedLimits.map { it.first })
        assertEquals(
            listOf(SdkErrorType.StateJournalRecordUndecodable.toString()),
            errorHandler.sdkErrorMessages.map {
                it.msg
            },
        )
    }

    @Test
    fun `missing session part id skips the state span silently`() {
        persist(span = sessionSpan(processIdentifier = PROCESS_ID, sessionPartId = null))
        journalFile().writeBytes(byteArrayOf(0x08, 0x63))
        createReader().readPersistedSessionParts()

        assertEquals(listOf("emb-session"), deliveredSpans().map { it.name })
        assertNoCountsOrErrors()
    }

    @Test
    fun `disabled recorder ignores the journal and deletes it with the part`() {
        persist(span = sessionSpan(), snapshots = listOf(snapshot("running", startSequence = null)))
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"))
        val v1Config = FakeConfigService(
            config = EmbraceConfig(persistence = {
                PersistenceConfig(multiFileEnabled = { true })
            }),
        )
        createReader(v1Config).readPersistedSessionParts(performingResurrection = true)

        val spans = deliveredSpans()
        assertTrue(spans.none { it.name == "emb-states" })
        assertNull(spans.endSequenceOf("running"))
        assertTrue(sessionsDir.list().isNullOrEmpty())
        assertNoCountsOrErrors()
    }

    @Test
    fun `native crash receives the last journaled values`() {
        persist(span = sessionSpan())
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"), change(42, "Home", name = "screen-automatic"))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        val state = checkNotNull(nativeCrashService.statesSent.single())
        assertEquals("network=wan;screen-automatic=Home", state.snapshot.packed())
        assertEquals(42L, state.snapshot.sequence)
        assertTrue(state.staleNames.isEmpty())
    }

    @Test
    fun `per-state limit record marks that state stale on the crash log`() {
        persist(span = sessionSpan())
        writeJournal(
            opening(DEAD_PROCESS_ID),
            change(41, "Home", name = "screen-automatic"),
            StateJournalRecord.LimitReached("network", 100, 42, 1_042),
        )
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)
        assertEquals(listOf("network"), checkNotNull(nativeCrashService.statesSent.single()).staleNames)
    }

    @Test
    fun `global limit record marks all states stale on the crash log`() {
        persist(span = sessionSpan())
        writeJournal(
            opening(DEAD_PROCESS_ID),
            change(41, "Home", name = "screen-automatic"),
            StateJournalRecord.LimitReached(null, 10_000, 42, 1_042),
        )
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)
        assertEquals(listOf("network", "screen-automatic"), checkNotNull(nativeCrashService.statesSent.single()).staleNames)
    }

    @Test
    fun `stop record marks all states stale on the crash log`() {
        persist(span = sessionSpan())
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "Home", name = "screen-automatic"), StateJournalRecord.Stop)
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)
        assertEquals(listOf("network", "screen-automatic"), checkNotNull(nativeCrashService.statesSent.single()).staleNames)
    }

    @Test
    fun `native crash without a journal receives no state`() {
        persist(span = sessionSpan())
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        assertEquals(listOf(null), nativeCrashService.statesSent)
    }

    @Test
    fun `spanless dead part is dropped after its native crash is sent with journal state`() {
        persist(span = otherSpan())
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"))
        nativeCrashService.addNativeCrashData(nativeCrash())
        // not the pass at launch: the journal alone says the part is another process's
        createReader().readPersistedSessionParts(performingResurrection = false)

        assertTrue(intakeService.intakeList.isEmpty())
        assertTrue(sessionsDir.list().isNullOrEmpty())
        val (crash, described) = nativeCrashService.nativeCrashesSent.single()
        assertEquals(PART.sessionPartId, crash.sessionPartId)
        assertEquals(
            mapOf(
                DEAD_PROCESS_ID to DEAD_PROCESS_ID,
                "background" to "background",
                PART.sessionPartId to PART.sessionPartId,
                PART.userSessionId to PART.userSessionId,
            ),
            described,
        )
        assertEquals("network=wan", checkNotNull(nativeCrashService.statesSent.single()).snapshot.packed())
        assertTrue(nativeCrashService.getNativeCrashes().isEmpty())
        with(crashEnvelopes.createdEnvelopes.single()) {
            assertEquals("1.0.0", resource?.appVersion)
            assertEquals("fake-user", metadata?.username)
        }
    }

    @Test
    fun `spanless dead part with unreadable journal defers its native crash`() {
        persist(span = otherSpan())
        journalFile().writeBytes(byteArrayOf(0x08, 0x63))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        assertTrue(intakeService.intakeList.isEmpty())
        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(1, nativeCrashService.getNativeCrashes().size)
        assertTrue(sessionsDir.list().isNullOrEmpty())
        assertEquals(listOf(StateCount.JOURNAL_UNREAD.telemetryName), telemetryService.appliedLimits.map { it.first })
    }

    @Test
    fun `spanless part with anonymous journal is treated as live outside the startup pass`() {
        persist(span = otherSpan())
        writeJournal(opening(""), change(41, "wan"))
        createReader().readPersistedSessionParts(performingResurrection = false)

        assertEquals(listOf("other"), deliveredSpans().map { it.name })
        assertEquals(listOf(StateCount.JOURNAL_UNREAD.telemetryName), telemetryService.appliedLimits.map { it.first })
    }

    @Test
    fun `spanless part with anonymous journal is dropped by the startup pass with its crash deferred`() {
        persist(span = otherSpan())
        writeJournal(opening(""), change(41, "wan"))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        assertTrue(intakeService.intakeList.isEmpty())
        assertTrue(sessionsDir.list().isNullOrEmpty())
        // nothing says whose part it was, so its journal gives its crash no state
        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(1, nativeCrashService.getNativeCrashes().size)
        assertEquals(listOf(StateCount.JOURNAL_UNREAD.telemetryName), telemetryService.appliedLimits.map { it.first })
    }

    @Test
    fun `journal that names no process still serves a part whose session span names one`() {
        persist(span = sessionSpan(processIdentifier = DEAD_PROCESS_ID), snapshots = listOf(snapshot("running", startSequence = 40)))
        writeJournal(opening(""), change(41, "wan"))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = false)

        val spans = deliveredSpans()
        assertEquals("emb-states", spans.last().name)
        assertEquals("41", spans.endSequenceOf("running"))
        assertEquals(mapOf(DEAD_PROCESS_ID to DEAD_PROCESS_ID), nativeCrashService.nativeCrashesSent.single().second)
        assertEquals("network=wan", checkNotNull(nativeCrashService.statesSent.single()).snapshot.packed())
        assertNoCountsOrErrors()
    }

    @Test
    fun `dead part that cannot be reconstructed from its files is dropped and its native crash deferred`() {
        persist(span = sessionSpan())
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"))
        File(File(sessionsDir, PART.dirName), METADATA_FILE_NAME).delete()
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        assertTrue(intakeService.intakeList.isEmpty())
        assertTrue(sessionsDir.list().isNullOrEmpty())
        // its journal went with it unread, so the crash is left for later with nothing of the part's state
        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(1, nativeCrashService.getNativeCrashes().size)
    }

    @Test
    fun `garbled limit record does not hide a limit that the close tally carries`() {
        persist(span = sessionSpan(processIdentifier = PROCESS_ID))
        val offsets = writeJournal(
            opening(PROCESS_ID),
            change(41, "wan"),
            StateJournalRecord.LimitReached("network", 1, 42, 1_042),
            StateJournalRecord.Close(42, 1, null, listOf(StateTally("network", 1, 0, 1, StateValue("network", "none", false), 42))),
        )
        RandomAccessFile(journalFile(), "rw").use { file ->
            file.seek(offsets[2] + FRAME_HEADER_BYTES)
            file.write(ByteArray((offsets[3] - offsets[2] - FRAME_HEADER_BYTES).toInt()) { -1 })
        }
        createReader().readPersistedSessionParts()

        with(deliveredSpans().last()) {
            assertEquals("emb-states", name)
            assertEquals("1", attributes?.findAttributeValue("emb.app.state.change_limit.network"))
            assertEquals("1", attributes?.findAttributeValue("emb.app.state.dropped_count.network"))
            assertNull(attributes?.findAttributeValue("emb.app.state.truncated"))
        }
        assertEquals(
            listOf(SdkErrorType.StateJournalRecordUndecodable.toString()),
            errorHandler.sdkErrorMessages.map {
                it.msg
            },
        )
    }

    @Test
    fun `dead part with an unnamed ended session span and a second running one leaves its crash unmatched`() {
        persist(
            span = sessionSpan(sessionPartId = null),
            snapshots = listOf(sessionSpan().copy(spanId = OTHER_SPAN_ID, endTimeNanos = null)),
        )
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        assertTrue(intakeService.intakeList.isEmpty())
        assertTrue(sessionsDir.list().isNullOrEmpty())
        // the part's own span is the one that ended, and it carries no id to pick the crash by: the directory's id
        // does not stand in for it
        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(1, nativeCrashService.getNativeCrashes().size)
    }

    @Test
    fun `dead part whose journal has an unusable first record gets no end numbers and no crash state`() {
        persist(span = sessionSpan(), snapshots = listOf(snapshot("running", startSequence = null)))
        // a version this SDK reads, and then a record frame whose content is no record
        journalFile().writeBytes(byteArrayOf(0x08, 0x01, 0x12, 0x02, 0x7F, 0x7F))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        val spans = deliveredSpans()
        assertTrue(spans.none { it.name == "emb-states" })
        assertNull(spans.endSequenceOf("running"))
        assertNull(spans.endSequenceOf("emb-session"))
        assertEquals(listOf(null), nativeCrashService.statesSent)
        assertEquals(listOf(StateCount.JOURNAL_UNREAD.telemetryName), telemetryService.appliedLimits.map { it.first })
        assertEquals(
            listOf(SdkErrorType.StateJournalRecordUndecodable.toString()),
            errorHandler.sdkErrorMessages.map {
                it.msg
            },
        )
    }

    @Test
    fun `journal that holds its version frame twice is left unread, counted and reported`() {
        persist(span = sessionSpan(processIdentifier = PROCESS_ID))
        writeJournal(opening(PROCESS_ID), change(41, "wan"))
        val written = journalFile().readBytes()
        journalFile().writeBytes(written.copyOf(VERSION_FRAME_BYTES.toInt()) + written)
        createReader().readPersistedSessionParts()

        assertEquals(listOf("emb-session"), deliveredSpans().map { it.name })
        assertEquals(listOf(StateCount.JOURNAL_UNREAD.telemetryName), telemetryService.appliedLimits.map { it.first })
        assertEquals(
            listOf(SdkErrorType.StateJournalRecordUndecodable.toString()),
            errorHandler.sdkErrorMessages.map {
                it.msg
            },
        )
    }

    @Test
    fun `crash log holds the earlier value of a state whose last change was skipped, with no stale name`() {
        persist(span = sessionSpan())
        val offsets = writeJournal(
            opening(DEAD_PROCESS_ID),
            change(41, "wan"),
            change(42, "Home", name = "screen-automatic"),
            change(43, "garbled"),
        )
        RandomAccessFile(journalFile(), "rw").use { file ->
            file.seek(offsets[3] + FRAME_HEADER_BYTES)
            file.write(ByteArray((file.length() - offsets[3] - FRAME_HEADER_BYTES).toInt()) { -1 })
        }
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        // the network's last change is gone, so the log says what the change before it had given, as of the highest
        // number the journal still holds, and nothing marks that value as doubtful
        val state = checkNotNull(nativeCrashService.statesSent.single())
        assertEquals("network=wan;screen-automatic=Home", state.snapshot.packed())
        assertEquals(42L, state.snapshot.sequence)
        assertTrue(state.staleNames.isEmpty())
    }

    @Test
    fun `unbuildable state span is counted and reported once`() {
        persist(span = sessionSpan(processIdentifier = PROCESS_ID, sessionPartId = PART.sessionPartId).copy(endTimeNanos = null))
        writeJournal(opening(PROCESS_ID), change(41, "wan"), CLOSE)
        intakeService.pendingResults.add(IntakeResult.RETRYABLE_FAILURE)
        val reader = createReader()
        reader.readPersistedSessionParts()
        reader.readPersistedSessionParts()

        assertEquals(listOf("emb-session"), deliveredSpans().map { it.name })
        assertEquals(listOf(StateCount.JOURNAL_UNREAD.telemetryName), telemetryService.appliedLimits.map { it.first })
        assertEquals(listOf(SdkErrorType.StateChangeLogBuildFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `skipped journal records are reported on each read and leave the state span unmarked`() {
        persist(span = sessionSpan(processIdentifier = PROCESS_ID))
        val offsets = writeJournal(
            opening(PROCESS_ID),
            change(41, "wan"),
            change(42, "garbled"),
            change(43, "retagged"),
            change(45, "none"),
            change(44, "late"),
            change(46, "wifi"),
            StateJournalRecord.Close(46, 0, null, emptyList()),
        )
        RandomAccessFile(journalFile(), "rw").use { file ->
            // the record of change 42 keeps its frame and loses its content
            file.seek(offsets[2] + FRAME_HEADER_BYTES)
            file.write(ByteArray((offsets[3] - offsets[2] - FRAME_HEADER_BYTES).toInt()) { -1 })
            // the frame of change 43 is whole, under a tag that is not a record's
            file.seek(offsets[3])
            file.write(FOREIGN_FRAME_TAG)
        }
        intakeService.pendingResults.add(IntakeResult.RETRYABLE_FAILURE)
        val reader = createReader()
        reader.readPersistedSessionParts()
        reader.readPersistedSessionParts()

        with(deliveredSpans().last()) {
            assertEquals("emb-states", name)
            // changes 42, 43 and 44 are missing, and nothing on the span says so
            assertEquals(
                listOf("41", "45", "46"),
                checkNotNull(events).map {
                    it.attributes?.findAttributeValue("emb.app.state.seq")
                },
            )
            assertEquals(Span.Status.UNSET, status)
            assertNull(attributes?.findAttributeValue("emb.app.state.truncated"))
            assertNull(attributes?.findAttributeValue("emb.app.state.dropped_changes"))
        }
        assertTrue(telemetryService.appliedLimits.toString(), telemetryService.appliedLimits.isEmpty())
        val oneRead = listOf(
            SdkErrorType.StateJournalRecordUndecodable,
            SdkErrorType.StateJournalFrameUnknown,
            SdkErrorType.StateJournalChangeOutOfOrder,
        ).map { it.toString() }
        assertEquals(oneRead + oneRead, errorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `skipped journal record marks no state stale on the crash log`() {
        persist(span = sessionSpan(), snapshots = listOf(snapshot("running", startSequence = 41)))
        val offsets =
            writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"), change(42, "garbled"), change(43, "none"))
        RandomAccessFile(journalFile(), "rw").use { file ->
            file.seek(offsets[2] + FRAME_HEADER_BYTES)
            file.write(ByteArray((offsets[3] - offsets[2] - FRAME_HEADER_BYTES).toInt()) { -1 })
        }
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        val state = checkNotNull(nativeCrashService.statesSent.single())
        assertEquals("network=none", state.snapshot.packed())
        assertEquals(43L, state.snapshot.sequence)
        assertTrue(state.staleNames.isEmpty())
        assertEquals("43", deliveredSpans().endSequenceOf("running"))
        assertEquals(
            listOf(SdkErrorType.StateJournalRecordUndecodable.toString()),
            errorHandler.sdkErrorMessages.map {
                it.msg
            },
        )
    }

    @Test
    fun `journal bytes that give no frame end are reported, counted and read as a stop`() {
        persist(span = sessionSpan())
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"))
        journalFile().appendBytes(GROUP_START + byteArrayOf(0x01, 0x02))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        with(deliveredSpans().last()) {
            assertEquals("emb-states", name)
            assertEquals("true", attributes?.findAttributeValue("emb.app.state.truncated"))
            assertEquals(1, checkNotNull(events).size)
        }
        assertEquals(listOf("network"), checkNotNull(nativeCrashService.statesSent.single()).staleNames)
        assertEquals(listOf(StateCount.JOURNAL_UNREAD.telemetryName), telemetryService.appliedLimits.map { it.first })
        assertEquals(
            listOf(SdkErrorType.StateJournalRecordUndecodable.toString()),
            errorHandler.sdkErrorMessages.map {
                it.msg
            },
        )
    }

    @Test
    fun `missing session span start skips the state span silently`() {
        persist(span = sessionSpan(processIdentifier = PROCESS_ID).copy(startTimeNanos = null))
        journalFile().writeBytes(byteArrayOf(0x08, 0x63))
        createReader().readPersistedSessionParts()

        assertEquals(listOf("emb-session"), deliveredSpans().map { it.name })
        assertNoCountsOrErrors()
    }

    @Test
    fun `dead part whose session span has no start still gets end numbers and a stamped crash`() {
        persist(
            span = otherSpan(),
            snapshots = listOf(
                sessionSpan().copy(startTimeNanos = null, endTimeNanos = null),
                snapshot("running", startSequence = 41),
            ),
        )
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"), change(42, "none"))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        val spans = deliveredSpans()
        assertTrue(spans.none { it.name == "emb-states" })
        assertEquals("42", spans.endSequenceOf("running"))
        assertEquals("42", spans.endSequenceOf("emb-session"))
        assertEquals("network=none", checkNotNull(nativeCrashService.statesSent.single()).snapshot.packed())
        assertNoCountsOrErrors()
    }

    @Test
    fun `crash of a dead part names the process its journal records when its span records none`() {
        persist(span = sessionSpan(processIdentifier = null))
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"))
        nativeCrashService.addNativeCrashData(nativeCrash())
        // not the pass at launch: the journal alone says the part is another process's
        createReader().readPersistedSessionParts(performingResurrection = false)

        assertEquals(mapOf(DEAD_PROCESS_ID to DEAD_PROCESS_ID), nativeCrashService.nativeCrashesSent.single().second)
        assertEquals("network=wan", checkNotNull(nativeCrashService.statesSent.single()).snapshot.packed())
    }

    @Test
    fun `crash of a dead part names no process when neither its span nor its journal records one`() {
        persist(span = sessionSpan(processIdentifier = null))
        writeJournal(opening(""), change(41, "wan"))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        // in particular not the process that is reading the part
        assertEquals(emptyMap<String, String>(), nativeCrashService.nativeCrashesSent.single().second)
        // and the part's envelope is kept where the envelope of a log that names no process is looked for
        val lookedUpBy =
            createNativeCrashEnvelopeMetadata(sessionPartId = PART.sessionPartId, userSessionId = PART.userSessionId)
        assertNotNull(crashEnvelopes.get(lookedUpBy))
        assertEquals("network=wan", checkNotNull(nativeCrashService.statesSent.single()).snapshot.packed())
        assertEquals(listOf("emb-session", "emb-states"), deliveredSpans().map { it.name })
        assertNoCountsOrErrors()
    }

    @Test
    fun `crash of a dead part without a journal names no process either when its span records none`() {
        persist(span = sessionSpan(processIdentifier = null))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        assertCrashNamesNoProcessAndHasNoState()
    }

    @Test
    fun `crash of a dead part with an unusable journal names no process either when its span records none`() {
        persist(span = sessionSpan(processIdentifier = null))
        journalFile().writeBytes(byteArrayOf(0x08, 0x63))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        assertCrashNamesNoProcessAndHasNoState()
    }

    @Test
    fun `crash of a dead part still names the reading process where journals are not read`() {
        persist(span = sessionSpan(processIdentifier = null))
        nativeCrashService.addNativeCrashData(nativeCrash())
        val v1Config = FakeConfigService(
            config = EmbraceConfig(persistence = {
                PersistenceConfig(multiFileEnabled = { true })
            }),
        )
        createReader(v1Config).readPersistedSessionParts(performingResurrection = true)

        assertEquals(mapOf(PROCESS_ID to PROCESS_ID), nativeCrashService.nativeCrashesSent.single().second)
        assertEquals(listOf(null), nativeCrashService.statesSent)
    }

    @Test
    fun `dead part with an unnamed session span still reads its journal and leaves its crash unmatched`() {
        persist(
            span = otherSpan(),
            snapshots = listOf(
                sessionSpan(sessionPartId = null).copy(endTimeNanos = null),
                snapshot("running", startSequence = 40),
            ),
        )
        val offsets =
            writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"), change(42, "garbled"), change(43, "none"))
        RandomAccessFile(journalFile(), "rw").use { file ->
            file.seek(offsets[2] + FRAME_HEADER_BYTES)
            file.write(ByteArray((offsets[3] - offsets[2] - FRAME_HEADER_BYTES).toInt()) { -1 })
        }
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        val spans = deliveredSpans()
        assertTrue(spans.none { it.name == "emb-states" })
        assertEquals("43", spans.endSequenceOf("running"))
        // nothing ties the crash to the part, so it is left for later and gets none of the part's state
        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(1, nativeCrashService.getNativeCrashes().size)
        // no counter moves for this part, while the skipped record still raises its error
        assertTrue(telemetryService.appliedLimits.toString(), telemetryService.appliedLimits.isEmpty())
        assertEquals(
            listOf(SdkErrorType.StateJournalRecordUndecodable.toString()),
            errorHandler.sdkErrorMessages.map {
                it.msg
            },
        )
    }

    @Test
    fun `crash picked by an empty part id gets none of the part's state`() {
        val emptyId = Attribute(key = EmbSessionAttributes.EMB_SESSION_PART_ID, data = "")
        val span = sessionSpan(sessionPartId = null)
        persist(span = span.copy(attributes = span.attributes.orEmpty() + emptyId))
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"))
        nativeCrashService.addNativeCrashData(nativeCrash().copy(sessionPartId = ""))
        createReader().readPersistedSessionParts(performingResurrection = true)

        // a crash with no part id and a span with an empty one pick each other, which says nothing of where the crash was
        assertEquals(listOf(null), nativeCrashService.statesSent)
    }

    @Test
    fun `dead part with an ended and a running session span under one id is delivered with the ended one`() {
        persist(span = sessionSpan(), snapshots = listOf(sessionSpan().copy(endTimeNanos = null, name = "emb-session-earlier")))
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        assertEquals(listOf("emb-session", "emb-states"), deliveredSpans().map { it.name })
        assertEquals("true", deliveredSpans().last().attributes?.findAttributeValue("emb.app.state.truncated"))
        assertEquals("network=wan", checkNotNull(nativeCrashService.statesSent.single()).snapshot.packed())
        assertEquals(mapOf(DEAD_PROCESS_ID to DEAD_PROCESS_ID), nativeCrashService.nativeCrashesSent.single().second)
    }

    @Test
    fun `dead part with an ended and a running session span under two ids is dropped after its crash is sent with journal state`() {
        persist(
            span = sessionSpan(),
            snapshots = listOf(sessionSpan(processIdentifier = "other").copy(spanId = OTHER_SPAN_ID, endTimeNanos = null)),
        )
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        assertTrue(intakeService.intakeList.isEmpty())
        assertTrue(sessionsDir.list().isNullOrEmpty())
        // matched and described by the span that ended
        val (crash, described) = nativeCrashService.nativeCrashesSent.single()
        assertEquals(PART.sessionPartId, crash.sessionPartId)
        assertEquals(mapOf(DEAD_PROCESS_ID to DEAD_PROCESS_ID), described)
        assertEquals("network=wan", checkNotNull(nativeCrashService.statesSent.single()).snapshot.packed())
        assertTrue(nativeCrashService.getNativeCrashes().isEmpty())
    }

    @Test
    fun `dead part with two session span ids and no journal defers its native crash`() {
        persist(span = sessionSpan(), snapshots = listOf(sessionSpan().copy(spanId = OTHER_SPAN_ID, endTimeNanos = null)))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = true)

        assertTrue(intakeService.intakeList.isEmpty())
        assertTrue(sessionsDir.list().isNullOrEmpty())
        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(1, nativeCrashService.getNativeCrashes().size)
    }

    @Test
    fun `dead part with two ended session spans is handled as one with none`() {
        persist(span = sessionSpan(), secondSpan = sessionSpan().copy(spanId = OTHER_SPAN_ID))
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader().readPersistedSessionParts(performingResurrection = false)

        assertTrue(intakeService.intakeList.isEmpty())
        assertTrue(sessionsDir.list().isNullOrEmpty())
        // described by what the directory and the journal record, as nothing is taken from either span
        assertEquals(
            mapOf(
                DEAD_PROCESS_ID to DEAD_PROCESS_ID,
                "background" to "background",
                PART.sessionPartId to PART.sessionPartId,
                PART.userSessionId to PART.userSessionId,
            ),
            nativeCrashService.nativeCrashesSent.single().second,
        )
        assertEquals("network=wan", checkNotNull(nativeCrashService.statesSent.single()).snapshot.packed())
    }

    @Test
    fun `dead part whose resurrection throws is dropped and its native crash deferred`() {
        persist(span = sessionSpan())
        writeJournal(opening(DEAD_PROCESS_ID), change(41, "wan"))
        nativeCrashService.addNativeCrashData(nativeCrash())
        createReader(restoreDecisionProvider = { error("restore decision unavailable") })
            .readPersistedSessionParts(performingResurrection = true)

        assertTrue(intakeService.intakeList.isEmpty())
        assertTrue(sessionsDir.list().isNullOrEmpty())
        // only a part with no single session span has its crash sent ahead of the deletion
        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(1, nativeCrashService.getNativeCrashes().size)
    }

    private fun createReader(
        configService: FakeConfigService = createStateV2ConfigService(),
        restoreDecisionProvider: () -> UserSessionRestoreDecision? = { null },
    ) = SessionPartReader(
        sessionsDir = lazy { sessionsDir },
        directoryStore = directoryStore,
        reconstructionService = SessionReconstructionService(lazy { sessionsDir }, errorHandler),
        intakeService = intakeService,
        writeTracker = SessionPartWriteTracker(),
        deadPartResurrector = MultiFileDeadPartResurrector(
            resurrector = SessionPartResurrector(crashEnvelopes),
            nativeCrashServiceProvider = { nativeCrashService },
            restoreDecisionProvider = restoreDecisionProvider,
        ),
        processIdProvider = { PROCESS_ID },
        configService = configService,
        errorHandler = errorHandler,
        telemetryService = telemetryService,
    )

    private fun persist(span: Span, snapshots: List<Span> = emptyList(), secondSpan: Span? = null) {
        directoryStore.create(PART)
        executor.runCurrentlyBlocked()
        val target = SessionPartWriteTarget(lazy { sessionsDir }, clock) { PART }
        SessionMetadataWriter(
            target = target,
            metadataSource = { EnvelopeMetadata(username = "fake-user") },
            resourceSource = { EnvelopeResource(appVersion = "1.0.0") },
            envelopeVersion = SESSION_ENVELOPE_VERSION,
            envelopeType = SESSION_ENVELOPE_TYPE,
            sharedLibSymbolMappingSource = { null },
            errorHandler = errorHandler,
        ).write()
        CompletedSpansWriter(target, errorHandler).write(listOfNotNull(span, secondSpan))
        if (snapshots.isNotEmpty()) {
            SpanSnapshotsWriter(target, errorHandler).write(snapshots)
        }
    }

    /**
     * Writes [records] as the part's journal, and returns the offset in the file at which each begins.
     */
    private fun writeJournal(vararg records: StateJournalRecord): List<Long> {
        val writer = StateJournalWriter(SessionPartWriteTarget(lazy { sessionsDir }, clock) { PART }, errorHandler)
        var end = VERSION_FRAME_BYTES
        val offsets = records.map { record ->
            assertTrue(writer.append(record))
            end.also { end = journalFile().length() }
        }
        writer.close()
        return offsets
    }

    private fun journalFile() = File(File(sessionsDir, PART.dirName), "state_journal.pb")

    @Suppress("UNCHECKED_CAST")
    private fun deliveredSpans(): List<Span> =
        checkNotNull((intakeService.intakeList.last().envelope.data as SessionPartPayload).spans)

    private fun List<Span>.endSequenceOf(name: String): String? =
        single { it.name == name }.attributes?.findAttributeValue("emb.app.state.end_seq")

    private fun assertCrashNamesNoProcessAndHasNoState() {
        assertEquals(emptyMap<String, String>(), nativeCrashService.nativeCrashesSent.single().second)
        assertEquals(listOf(null), nativeCrashService.statesSent)
        // filed where the envelope of a log that names no process is looked for
        val lookedUpBy =
            createNativeCrashEnvelopeMetadata(sessionPartId = PART.sessionPartId, userSessionId = PART.userSessionId)
        assertNotNull(crashEnvelopes.get(lookedUpBy))
    }

    private fun assertNoCountsOrErrors() {
        assertTrue(telemetryService.appliedLimits.toString(), telemetryService.appliedLimits.isEmpty())
        assertTrue(errorHandler.sdkErrorMessages.toString(), errorHandler.sdkErrorMessages.isEmpty())
    }

    private fun opening(processIdentifier: String) = StateJournalRecord.Opening(
        processIdentifier = processIdentifier,
        sequence = 40,
        partStartTimeMs = 1_000,
        values = listOf(StateValue("network", "wifi", false)),
        notInSessionCounts = emptyList(),
    )

    private fun change(sequence: Long, value: String, name: String = "network") =
        StateJournalRecord.Change(sequence, 1_000 + sequence, name, value, false, emptyList())

    private fun nativeCrash() = NativeCrashData(
        nativeCrashId = "crash-id",
        sessionPartId = PART.sessionPartId,
        userSessionId = PART.userSessionId,
        timestamp = FakeClock.DEFAULT_FAKE_CURRENT_TIME,
        crash = "crash",
        symbols = null,
    )

    private fun sessionSpan(
        processIdentifier: String? = DEAD_PROCESS_ID,
        sessionPartId: String? = PART.sessionPartId,
    ) = Span(
        traceId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
        spanId = "aaaaaaaaaaaaaaa1",
        name = "emb-session",
        startTimeNanos = 1726739283136000000L,
        endTimeNanos = 1726739284136000000L,
        status = Span.Status.UNSET,
        events = emptyList(),
        attributes = listOfNotNull(
            Attribute(key = "emb.type", data = "ux.session"),
            processIdentifier?.let { Attribute(key = EmbSessionAttributes.EMB_PROCESS_IDENTIFIER, data = it) },
            sessionPartId?.let { Attribute(key = EmbSessionAttributes.EMB_SESSION_PART_ID, data = it) },
        ),
        links = emptyList(),
    )

    /** A span that is not the part's own, so the part has none. */
    private fun otherSpan() = sessionSpan(processIdentifier = null, sessionPartId = null).copy(
        spanId = "aaaaaaaaaaaaaaa2",
        name = "other",
        attributes = listOf(Attribute(key = "emb.type", data = "perf")),
    )

    private fun snapshot(name: String, startSequence: Long?) = Span(
        traceId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
        spanId = String.format(Locale.US, "%016x", name.hashCode().toLong() and UNSIGNED_INT_MASK),
        name = name,
        startTimeNanos = 1726739283236000000L,
        status = Span.Status.UNSET,
        events = emptyList(),
        attributes = listOfNotNull(
            Attribute(key = "emb.type", data = "perf"),
            startSequence?.let { Attribute(key = "emb.app.state.seq", data = it.toString()) },
        ),
        links = emptyList(),
    )

    private companion object {
        const val PROCESS_ID = "cccccccccccccccccccccccccccccccc"
        const val DEAD_PROCESS_ID = "dddddddddddddddddddddddddddddddd"

        // fewer than the last record holds, so the file ends inside it
        const val CUT_BYTES = 3L

        // the journal's version, which comes before its first record
        const val VERSION_FRAME_BYTES = 2L

        // a tag and a one-byte length, which is what a record shorter than 128 bytes has before it
        const val FRAME_HEADER_BYTES = 2L

        // field 7 with a length-delimited payload, where a record is field 2
        const val FOREIGN_FRAME_TAG = 0x3A

        // field 7 as the start of a group, which carries no length
        val GROUP_START = byteArrayOf(0x3B)
        const val OTHER_SPAN_ID = "aaaaaaaaaaaaaaa3"

        // the file of a part that holds its envelope's resource and metadata
        const val METADATA_FILE_NAME = "metadata.pb"
        const val UNSIGNED_INT_MASK = 0xFFFFFFFFL

        val PART = SessionPartDirectory(
            timestamp = FakeClock.DEFAULT_FAKE_CURRENT_TIME,
            uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            sessionPartId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )
        val CLOSE = StateJournalRecord.Close(42, 0, null, emptyList())
    }
}
