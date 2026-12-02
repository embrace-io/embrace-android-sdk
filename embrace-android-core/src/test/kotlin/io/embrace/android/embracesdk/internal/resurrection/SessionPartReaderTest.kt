package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeCachedLogEnvelopeStore
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeIntakeService
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeNativeCrashService
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeResult
import io.embrace.android.embracesdk.internal.delivery.intake.IntakeService
import io.embrace.android.embracesdk.internal.envelope.session.SESSION_ENVELOPE_TYPE
import io.embrace.android.embracesdk.internal.envelope.session.SESSION_ENVELOPE_VERSION
import io.embrace.android.embracesdk.internal.instrumentation.crash.ndk.NativeCrashService
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.UserSessionRestoreDecision
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.FileStateJournalStorage
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadataWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectoryStore
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTracker
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.StateCounts
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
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
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class SessionPartReaderTest {

    private companion object {
        private const val PROCESS_ID = "cccccccccccccccccccccccccccccccc"
        private const val PERSISTED_PROCESS_ID = "dddddddddddddddddddddddddddddddd"
        private const val METADATA_FILE_NAME = "metadata.pb"
        private const val TERMINATION_REASON = "inactivity"
        private const val UNKNOWN_JOURNAL_VERSION = 9

        /**
         * How many bytes at the start of a journal file say which version it is.
         */
        private const val JOURNAL_VERSION_BYTES = 2

        private val partDirectory = SessionPartDirectory(
            timestamp = FakeClock.DEFAULT_FAKE_CURRENT_TIME,
            uuid = "c2610cd1-389f-422a-bfbc-25312c7a599a",
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            sessionPartId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
        )

        private val laterPartDirectory = SessionPartDirectory(
            timestamp = FakeClock.DEFAULT_FAKE_CURRENT_TIME + 1000,
            uuid = "d2610cd1-389f-422a-bfbc-25312c7a599a",
            userSessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            sessionPartId = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee",
        )

        private fun sessionSpan(
            processIdentifier: String? = PERSISTED_PROCESS_ID,
            sessionPartId: String? = null,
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

        private fun ids(vararg directories: SessionPartDirectory): List<String> =
            directories.map(SessionPartDirectory::sessionPartId)
    }

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private lateinit var sessionsDir: File
    private lateinit var clock: FakeClock
    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var directoryStore: SessionPartDirectoryStore
    private lateinit var intakeService: FakeIntakeService
    private lateinit var slowIntake: SlowIntakeService
    private lateinit var writeTracker: SessionPartWriteTracker
    private lateinit var nativeCrashService: FakeNativeCrashService
    private var restoreDecision: UserSessionRestoreDecision? = null

    @Before
    fun setUp() {
        sessionsDir = tempFolder.newFolder("embrace_sessions_split")
        clock = FakeClock()
        executor = BlockingScheduledExecutorService(clock, true)
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        directoryStore = SessionPartDirectoryStore(lazy { sessionsDir }, BackgroundWorker(executor), clock, errorHandler)
        intakeService = FakeIntakeService()
        slowIntake = SlowIntakeService()
        writeTracker = SessionPartWriteTracker()
        nativeCrashService = FakeNativeCrashService()
        restoreDecision = null
    }

    @Test
    fun `a persisted session part is delivered to the intake service and deleted`() {
        persist(partDirectory)
        createReader().readPersistedSessionParts()

        val intake = intakeService.getIntakes<SessionPartPayload>().single()
        assertEquals(sessionSpan(), intake.envelope.getSessionPartSpan())
        assertEquals(SESSION_ENVELOPE_VERSION, intake.envelope.version)
        assertEquals(SESSION_ENVELOPE_TYPE, intake.envelope.type)

        with(intake.metadata) {
            assertEquals(partDirectory.timestamp, timestamp)
            assertEquals(partDirectory.uuid, uuid)
            assertEquals(partDirectory.userSessionId, userSessionId)
            assertEquals(partDirectory.sessionPartId, sessionPartId)
            assertEquals(SupportedEnvelopeType.SESSION, envelopeType)
            assertEquals(PayloadType.SESSION, payloadType)
            assertTrue(complete)
        }
        assertDeleted(partDirectory)
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    @Test
    fun `a dead session part is resurrected and taken in complete`() {
        terminateUserSession()
        persist(partDirectory)
        createReader().readPersistedSessionParts(performingResurrection = true)

        val intake = intakeService.intakeList.single()
        assertTrue(intake.metadata.complete)
        assertEquals(emptyList<Any>(), intakeService.cacheList)
        assertEquals("1", intake.envelope.sessionPartAttribute(EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART))
        assertEquals(TERMINATION_REASON, intake.envelope.sessionPartAttribute(EmbSessionAttributes.EMB_USER_SESSION_TERMINATION_REASON))
        assertDeleted(partDirectory)
    }

    @Test
    fun `a dead session part ends at the last time it had data written`() {
        val sessionSnapshot = sessionSpan().copy(endTimeNanos = null)
        val completedWork = sessionSpan().copy(
            spanId = "aaaaaaaaaaaaaaa3",
            name = "work",
            attributes = listOf(Attribute(key = "emb.type", data = "perf")),
        )
        // written a minute after anything the part's telemetry records a time for
        val lastWriteMs = checkNotNull(completedWork.endTimeNanos).nanosToMillis() + 60_000L
        persist(partDirectory, span = completedWork, snapshots = listOf(sessionSnapshot), writtenAtMs = lastWriteMs)
        createReader().readPersistedSessionParts()

        val sessionPartSpan = intakeService.getIntakes<SessionPartPayload>().single().envelope.getSessionPartSpan()
        assertEquals(lastWriteMs.millisToNanos(), sessionPartSpan?.endTimeNanos)
    }

    @Test
    fun `a dead session part that a later pass reaches is still resurrected`() {
        terminateUserSession()
        persistTwoParts()
        val reader = createReader(slowIntake)

        // the launch pass stops on the first part, so it doesn't reach the last part of the user session
        reader.readPersistedSessionParts(performingResurrection = true)
        assertEquals(ids(partDirectory), slowIntake.takenPartIds)

        // a later pass, which isn't the launch pass, reaches it and resurrects it all the same
        slowIntake.takes.single().store()
        slowIntake.stall = false
        reader.readPersistedSessionParts()

        val (first, last) = slowIntake.takes
        assertNull(first.envelope.sessionPartAttribute(EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART))
        assertEquals("1", last.envelope.sessionPartAttribute(EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART))
        assertDeleted(partDirectory, laterPartDirectory)
    }

    @Test
    fun `a session part this process persisted is not resurrected`() {
        terminateUserSession()
        persist(partDirectory, span = sessionSpan(processIdentifier = PROCESS_ID))
        createReader().readPersistedSessionParts()

        assertEquals(
            sessionSpan(processIdentifier = PROCESS_ID),
            intakeService.getIntakes<SessionPartPayload>().single().envelope.getSessionPartSpan(),
        )
    }

    @Test
    fun `a session part that records no process is only treated as dead by the launch pass`() {
        restoreDecision = UserSessionRestoreDecision.Restored(userSessionId = partDirectory.userSessionId, backgroundOnly = true)
        persist(partDirectory, span = sessionSpan(processIdentifier = null))
        persist(laterPartDirectory, span = sessionSpan(processIdentifier = null))
        writeTracker.markWriting(laterPartDirectory)
        val reader = createReader()

        reader.readPersistedSessionParts(performingResurrection = true)
        writeTracker.markComplete(laterPartDirectory)
        reader.readPersistedSessionParts()

        val (atLaunch, later) = intakeService.intakeList
        assertEquals("1", atLaunch.envelope.sessionPartAttribute(EmbSessionAttributes.EMB_IS_BACKGROUND_ONLY_PART))
        assertNull(later.envelope.sessionPartAttribute(EmbSessionAttributes.EMB_IS_BACKGROUND_ONLY_PART))
    }

    @Test
    fun `a dead session part's native crash is attached and only that crash is deleted`() {
        val crash = nativeCrash(partDirectory.sessionPartId)
        val otherCrash = nativeCrash("ffffffffffffffffffffffffffffffff")
        nativeCrashService.addNativeCrashData(crash)
        nativeCrashService.addNativeCrashData(otherCrash)
        persist(partDirectory, span = sessionSpan(sessionPartId = partDirectory.sessionPartId))
        createReader().readPersistedSessionParts()

        val envelope = intakeService.intakeList.single().envelope
        assertEquals(crash.nativeCrashId, envelope.sessionPartAttribute(EmbSessionAttributes.EMB_CRASH_ID))
        assertEquals(listOf(crash), nativeCrashService.nativeCrashesSent.map { it.first })
        assertEquals(listOf(otherCrash), nativeCrashService.getNativeCrashes())
    }

    @Test
    fun `each dead part a pass resurrects gets its own native crash`() {
        nativeCrashService.addNativeCrashData(nativeCrash(partDirectory.sessionPartId))
        nativeCrashService.addNativeCrashData(nativeCrash(laterPartDirectory.sessionPartId))
        persist(partDirectory, span = sessionSpan(sessionPartId = partDirectory.sessionPartId))
        persist(laterPartDirectory, span = sessionSpan(sessionPartId = laterPartDirectory.sessionPartId))

        createReader().readPersistedSessionParts()

        assertEquals(2, intakeService.intakeList.size)
        intakeService.intakeList.forEach { intake ->
            assertEquals(
                "crash-${intake.metadata.sessionPartId}",
                intake.envelope.sessionPartAttribute(EmbSessionAttributes.EMB_CRASH_ID),
            )
        }
    }

    @Test
    fun `a dead session part's native crash is only sent and deleted once the part is stored`() {
        val crash = nativeCrash(partDirectory.sessionPartId)
        nativeCrashService.addNativeCrashData(crash)
        persist(partDirectory, span = sessionSpan(sessionPartId = partDirectory.sessionPartId))
        intakeService.pendingResults.add(IntakeResult.RETRYABLE_FAILURE)
        val reader = createReader()

        // the part isn't stored, so its crash is neither sent nor deleted
        reader.readPersistedSessionParts()
        assertEquals(emptyList<NativeCrashData>(), nativeCrashService.nativeCrashesSent.map { it.first })
        assertEquals(listOf(crash), nativeCrashService.getNativeCrashes())

        // the retry finds the crash again, so the part still carries its id, and once it's stored the crash is sent
        reader.readPersistedSessionParts()
        val retried = intakeService.intakeList.last().envelope
        assertEquals(crash.nativeCrashId, retried.sessionPartAttribute(EmbSessionAttributes.EMB_CRASH_ID))
        assertEquals(listOf(crash), nativeCrashService.nativeCrashesSent.map { it.first })
        assertEquals(emptyList<NativeCrashData>(), nativeCrashService.getNativeCrashes())
    }

    @Test
    fun `a dead session part's native crash is left on disk when the part can never be stored`() {
        val crash = nativeCrash(partDirectory.sessionPartId)
        nativeCrashService.addNativeCrashData(crash)
        persist(partDirectory, span = sessionSpan(sessionPartId = partDirectory.sessionPartId))
        intakeService.pendingResults.add(IntakeResult.PERMANENT_FAILURE)
        createReader().readPersistedSessionParts()

        // the part is gone, and its crash is left for the next launch's resurrection to send on its own
        assertDeleted(partDirectory)
        assertEquals(emptyList<NativeCrashData>(), nativeCrashService.nativeCrashesSent.map { it.first })
        assertEquals(listOf(crash), nativeCrashService.getNativeCrashes())
    }

    @Test
    fun `a dead session part that cannot be resurrected is deleted and the pass moves on`() {
        persist(laterPartDirectory)
        // a second session span left as a snapshot makes the part hold two session spans once resurrected
        persist(partDirectory, snapshots = listOf(sessionSpan().copy(spanId = "aaaaaaaaaaaaaaa2", endTimeNanos = null)))
        createReader().readPersistedSessionParts()

        assertEquals(ids(laterPartDirectory), intakesAttempted())
        assertDeleted(partDirectory, laterPartDirectory)
        assertTrue(errorHandler.sdkErrorMessages.single().throwable is IllegalStateException)
    }

    @Test
    fun `the ids of every session part on disk are reported, delivered or not`() {
        persistTwoParts()
        writeTracker.markWriting(laterPartDirectory)

        assertEquals(setOf(partDirectory.sessionPartId, laterPartDirectory.sessionPartId), createReader().storedSessionPartIds())
    }

    @Test
    fun `the process that recorded the session part is preserved`() {
        persist(partDirectory)
        createReader().readPersistedSessionParts()
        assertEquals(PERSISTED_PROCESS_ID, intakeService.intakeList.single().metadata.processIdentifier)
    }

    @Test
    fun `the current process is used when the session part does not record one`() {
        persist(partDirectory, span = sessionSpan(processIdentifier = null))
        createReader().readPersistedSessionParts()
        assertEquals(PROCESS_ID, intakeService.intakeList.single().metadata.processIdentifier)
    }

    @Test
    fun `session parts are taken in serially in time order`() {
        persistTwoParts()
        slowIntake.stall = false
        createReader(slowIntake).readPersistedSessionParts()

        assertEquals(
            listOf(
                "take:${partDirectory.sessionPartId}",
                "wait:${partDirectory.sessionPartId}",
                "take:${laterPartDirectory.sessionPartId}",
                "wait:${laterPartDirectory.sessionPartId}",
            ),
            slowIntake.events,
        )
        assertDeleted(partDirectory, laterPartDirectory)
    }

    @Test
    fun `a session part that is still being written to is left alone`() {
        persist(partDirectory)
        writeTracker.markWriting(partDirectory)

        createReader().readPersistedSessionParts()

        assertNothingDelivered(retained = listOf(partDirectory))
    }

    @Test
    fun `a session part that cannot be reconstructed is deleted without being delivered or stopping the pass`() {
        persistTwoParts()
        assertTrue(File(File(sessionsDir, partDirectory.dirName), METADATA_FILE_NAME).delete())
        createReader().readPersistedSessionParts()

        assertEquals(ids(laterPartDirectory), intakesAttempted())
        assertDeleted(partDirectory, laterPartDirectory)
    }

    @Test
    fun `a session part intake that fails in a recoverable way stops the intake pass but its data is retained and intake is retried`() {
        persistTwoParts()
        intakeService.pendingResults.add(IntakeResult.RETRYABLE_FAILURE)
        val reader = createReader()

        // the part is kept and the pass stops, so the later part is not delivered ahead of it
        reader.readPersistedSessionParts()
        assertEquals(ids(partDirectory), intakesAttempted())
        assertRetained(partDirectory, laterPartDirectory)

        // the next pass is the retry, and it stores the part before the later one, so order is kept
        reader.readPersistedSessionParts()
        assertEquals(ids(partDirectory, partDirectory, laterPartDirectory), intakesAttempted())
        assertDeleted(partDirectory, laterPartDirectory)
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    @Test
    fun `a session part that fails its retry is deleted and the intake pass continues`() {
        persistTwoParts()
        intakeService.pendingResults.addAll(listOf(IntakeResult.RETRYABLE_FAILURE, IntakeResult.RETRYABLE_FAILURE))
        val reader = createReader()
        reader.readPersistedSessionParts()

        // one retry only, so a part that keeps failing cannot hold the parts behind it
        reader.readPersistedSessionParts()
        assertEquals(ids(partDirectory, partDirectory, laterPartDirectory), intakesAttempted())
        assertDeleted(partDirectory, laterPartDirectory)
        assertTrue(errorHandler.sdkErrorMessages.single().throwable is IllegalStateException)
    }

    @Test
    fun `a session part that fails storage in an unrecoverable way is deleted without a retry`() {
        persistTwoParts()
        intakeService.pendingResults.add(IntakeResult.PERMANENT_FAILURE)

        createReader().readPersistedSessionParts()

        // a failure that belongs to the payload would repeat on a retry, so the part's data is deleted, the failure
        // reported, and the later part is attempted in the same pass
        assertEquals(ids(partDirectory, laterPartDirectory), intakesAttempted())
        assertDeleted(partDirectory, laterPartDirectory)
        assertTrue(errorHandler.sdkErrorMessages.single().throwable is IllegalStateException)
    }

    @Test
    fun `a journal with an unknown format version is counted once across a retried intake`() {
        persistWithJournal()
        RandomAccessFile(journalFile(partDirectory), "rw").use {
            it.seek(1)
            it.write(UNKNOWN_JOURNAL_VERSION)
        }
        intakeService.pendingResults.add(IntakeResult.RETRYABLE_FAILURE)
        val telemetry = FakeInternalTelemetryService()
        val reader = createReader(stateRecorderEnabled = true, telemetryService = telemetry)

        reader.readPersistedSessionParts()
        reader.readPersistedSessionParts()

        assertEquals(ids(partDirectory, partDirectory), intakesAttempted())
        assertEquals(listOf<Span?>(null, null), changeLogsDelivered())
        assertEquals(listOf(StateCounts.JOURNAL_UNREAD to AppliedLimitType.DROP), telemetry.appliedLimits)
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    @Test
    fun `a journal whose first frame fails to parse gets one unread count and a read error per pass`() {
        persistWithJournal()
        val file = journalFile(partDirectory)
        file.writeBytes(file.readBytes().copyOf(JOURNAL_VERSION_BYTES) + byteArrayOf(0x12, 0x02, 0x7f, 0x7f))
        intakeService.pendingResults.add(IntakeResult.RETRYABLE_FAILURE)
        val telemetry = FakeInternalTelemetryService()
        val reader = createReader(stateRecorderEnabled = true, telemetryService = telemetry)

        reader.readPersistedSessionParts()
        reader.readPersistedSessionParts()

        assertEquals(ids(partDirectory, partDirectory), intakesAttempted())
        assertEquals(listOf<Span?>(null, null), changeLogsDelivered())
        assertEquals(listOf(StateCounts.JOURNAL_UNREAD to AppliedLimitType.DROP), telemetry.appliedLimits)
        val readFailures = errorHandler.sdkErrorMessages.filter { it.msg == SdkErrorType.StateJournalReadFail.toString() }
        assertEquals(2, readFailures.size)
    }

    @Test
    fun `a journal frame that fails to parse is reported on each read and the changes before it are still delivered`() {
        val beforeSecondChange = persistWithJournal()
        RandomAccessFile(journalFile(partDirectory), "rw").use {
            it.seek(beforeSecondChange + 2)
            it.write(byteArrayOf(0x7f, 0x7f, 0x7f, 0x7f))
        }
        intakeService.pendingResults.add(IntakeResult.RETRYABLE_FAILURE)
        val telemetry = FakeInternalTelemetryService()
        val reader = createReader(stateRecorderEnabled = true, telemetryService = telemetry)

        reader.readPersistedSessionParts()
        reader.readPersistedSessionParts()

        val readFailures = errorHandler.sdkErrorMessages.filter { it.msg == SdkErrorType.StateJournalReadFail.toString() }
        assertEquals(2, readFailures.size)
        assertEquals(emptyList<Pair<String, AppliedLimitType>>(), telemetry.appliedLimits)
        changeLogsDelivered().forEach { changeLog ->
            assertEquals(1, checkNotNull(changeLog).events?.size)
            assertEquals("true", changeLog.attributes?.single { it.key == "emb.app.state.truncated" }?.data)
        }
    }

    @Test
    fun `a dead session part that cannot be resurrected has its native crash sent with its journal's state`() {
        val crash = nativeCrash(partDirectory.sessionPartId)
        val laterCrash = nativeCrash(laterPartDirectory.sessionPartId)
        nativeCrashService.addNativeCrashData(crash)
        nativeCrashService.addNativeCrashData(laterCrash)

        // one part has no session part span at all, and the other holds two once its snapshot is counted
        persist(partDirectory, span = sessionSpan().copy(name = "not-a-session-span", attributes = emptyList()))
        persist(
            laterPartDirectory,
            span = sessionSpan(sessionPartId = laterPartDirectory.sessionPartId),
            snapshots = listOf(sessionSpan().copy(spanId = "aaaaaaaaaaaaaaa2", endTimeNanos = null)),
        )
        val journals = listOf(partDirectory, laterPartDirectory).map(::writeJournalWithOneChange)
        val telemetry = FakeInternalTelemetryService()

        // the first part names no process, so only the launch pass takes it for a dead one
        createReader(stateRecorderEnabled = true, telemetryService = telemetry)
            .readPersistedSessionParts(performingResurrection = true)

        assertTrue(intakesAttempted().isEmpty())
        assertDeleted(partDirectory, laterPartDirectory)
        assertTrue(journals.none(File::exists))
        assertEquals(emptyList<Pair<String, AppliedLimitType>>(), telemetry.appliedLimits)

        // each crash went out once with what its part's journal held, and is deleted so that nothing sends it again
        assertEquals(listOf(crash, laterCrash), nativeCrashService.nativeCrashesSent.map { it.first })

        // with no session part span there is no process to name, and this process's identifier is not put in its place
        val (sentMetadata, laterSentMetadata) = nativeCrashService.nativeCrashesSent.map { it.second.values.toSet() }
        assertEquals(setOf(ProcessState.BACKGROUND.description), sentMetadata)
        assertEquals(setOf(PERSISTED_PROCESS_ID), laterSentMetadata)
        assertTrue(nativeCrashService.getNativeCrashes().isEmpty())
        nativeCrashService.deadProcessStates.forEach { state ->
            assertEquals("a", checkNotNull(state).values.valueOf("network")?.text)
            assertEquals(1L, state.values.sequence)
        }
        assertEquals(2, nativeCrashService.deadProcessStates.size)
    }

    @Test
    fun `a dead session part that cannot be resurrected leaves its native crash unsent when its journal gives no state`() {
        val crash = nativeCrash(partDirectory.sessionPartId)
        val laterCrash = nativeCrash(laterPartDirectory.sessionPartId)
        nativeCrashService.addNativeCrashData(crash)
        nativeCrashService.addNativeCrashData(laterCrash)
        listOf(partDirectory, laterPartDirectory).forEach { directory ->
            persist(directory, span = sessionSpan().copy(name = "not-a-session-span", attributes = emptyList()))
        }

        // a journal of a version this reader does not know, read with the recorder on
        RandomAccessFile(writeJournalWithOneChange(partDirectory), "rw").use {
            it.seek(1)
            it.write(UNKNOWN_JOURNAL_VERSION)
        }
        val telemetry = FakeInternalTelemetryService()
        createReader(stateRecorderEnabled = true, telemetryService = telemetry)
            .readPersistedSessionParts(performingResurrection = true)
        assertEquals(listOf(StateCounts.JOURNAL_UNREAD to AppliedLimitType.DROP), telemetry.appliedLimits)

        // a journal that would read, with the recorder off. With no state to send the crash is not even looked up, so a
        // service that fails on a lookup adds no error to the one for each deleted part
        directoryStore.delete(laterPartDirectory)
        persist(laterPartDirectory, span = sessionSpan().copy(name = "not-a-session-span", attributes = emptyList()))
        writeJournalWithOneChange(laterPartDirectory)
        val failsOnLookup = object : NativeCrashService by nativeCrashService {
            override fun getNativeCrashes(): List<NativeCrashData> = error("looked up")
        }
        createReader(stateRecorderEnabled = false, nativeCrashService = failsOnLookup)
            .readPersistedSessionParts(performingResurrection = true)
        assertEquals(List(3) { "SessionPartReadFail" }, errorHandler.sdkErrorMessages.map { it.msg })

        assertDeleted(partDirectory, laterPartDirectory)
        assertTrue(nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(listOf(crash, laterCrash), nativeCrashService.getNativeCrashes())
    }

    @Test
    fun `a journal is left unread when this launch does not run the recorder`() {
        persistWithJournal()
        createReader(stateRecorderEnabled = false).readPersistedSessionParts()
        assertEquals(listOf<Span?>(null), changeLogsDelivered())
        assertDeleted(partDirectory)
    }

    @Test
    fun `no emb-states span is added to a live part whose payload lacks a session part span with a part id`() {
        // one part has no session part span, and the other's carries no part id
        persist(partDirectory, span = sessionSpan().copy(name = "not-a-session-span", attributes = emptyList()))
        persist(laterPartDirectory, span = sessionSpan(processIdentifier = PROCESS_ID))
        listOf(partDirectory, laterPartDirectory).forEach(::writeJournalWithOneChange)
        val telemetry = FakeInternalTelemetryService()

        createReader(stateRecorderEnabled = true, telemetryService = telemetry).readPersistedSessionParts()

        assertEquals(ids(partDirectory, laterPartDirectory), intakesAttempted())
        assertEquals(listOf<Span?>(null, null), changeLogsDelivered())
        assertDeleted(partDirectory, laterPartDirectory)
        assertEquals(emptyList<Pair<String, AppliedLimitType>>(), telemetry.appliedLimits)
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    @Test
    fun `reading persisted session parts is a no-op when there is nothing on disk`() {
        createReader().readPersistedSessionParts()

        assertNothingDelivered(retained = emptyList())
    }

    @Test
    fun `everything on disk is deleted when multi file persistence is disabled`() {
        persistTwoParts()
        assertTrue(File(sessionsDir, "unparseable.tmp").createNewFile())
        createReader(enabled = false).readPersistedSessionParts()

        assertEquals(emptyList<Any>(), intakeService.intakeList)
        assertEquals(emptyList<Any>(), intakeService.cacheList)
        assertFalse(sessionsDir.exists())
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    @Test
    fun `a session part whose intake times out twice is deleted and the intake pass continues`() {
        persistTwoParts()
        val reader = createReader(slowIntake)

        // the first timeout keeps the part and stops the pass before the later part is taken
        reader.readPersistedSessionParts()
        assertEquals(ids(partDirectory), slowIntake.takenPartIds)
        assertRetained(partDirectory, laterPartDirectory)
        assertNull(slowIntake.takes.first().cancelMayInterrupt)

        // the intake never finishes, so the next pass gives up on it, cancelling it without
        // interrupting it so it can't store the part later
        slowIntake.stall = false
        reader.readPersistedSessionParts()
        assertEquals(ids(partDirectory, laterPartDirectory), slowIntake.takenPartIds)
        assertEquals(2, slowIntake.takes.first().waits)
        assertEquals(false, slowIntake.takes.first().cancelMayInterrupt)
        assertDeleted(partDirectory, laterPartDirectory)
        assertEquals(
            listOf(TimeoutException::class, TimeoutException::class, IllegalStateException::class),
            errorHandler.sdkErrorMessages.map { it.throwable?.let { throwable -> throwable::class } },
        )
    }

    @Test
    fun `a timed out intake is waited on again by the next pass instead of retrying it from scratch`() {
        persistTwoParts()
        val reader = createReader(slowIntake)
        reader.readPersistedSessionParts()

        // the first intake finishes while the next pass waits on it
        val firstTake = slowIntake.takes.single()
        firstTake.onNextWait = firstTake::store
        slowIntake.stall = false
        reader.readPersistedSessionParts()

        assertEquals(ids(partDirectory, laterPartDirectory), slowIntake.takenPartIds)
        assertEquals(2, firstTake.waits)
        assertDeleted(partDirectory, laterPartDirectory)
    }

    @Test
    fun `a session part left by a timed out pass is retried when there is a new reader instance`() {
        persistTwoParts()
        createReader(slowIntake).readPersistedSessionParts()
        slowIntake.stall = false
        createReader(slowIntake).readPersistedSessionParts()

        assertEquals(ids(partDirectory, partDirectory, laterPartDirectory), slowIntake.takenPartIds)
        assertEquals(1, slowIntake.takes.first().waits)
        assertDeleted(partDirectory, laterPartDirectory)
    }

    @Test
    fun `a recoverable failure reported after the intake timed out will still be retried`() {
        persistTwoParts()
        val reader = createReader(slowIntake)
        reader.readPersistedSessionParts()

        // the late failure is picked up by the next pass, which holds the part for its retry
        slowIntake.takes.single().fail(IntakeResult.RETRYABLE_FAILURE)
        slowIntake.stall = false
        reader.readPersistedSessionParts()
        assertEquals(ids(partDirectory), slowIntake.takenPartIds)
        assertRetained(partDirectory, laterPartDirectory)

        // the retry takes in the previously failed part and stores it before the later part
        reader.readPersistedSessionParts()
        assertEquals(ids(partDirectory, partDirectory, laterPartDirectory), slowIntake.takenPartIds)
        assertDeleted(partDirectory, laterPartDirectory)
    }

    @Test
    fun `an unrecoverable failure after an initial intake time out deletes the part and doesn't retry`() {
        persistTwoParts()
        val reader = createReader(slowIntake)
        reader.readPersistedSessionParts()

        // the late failure is picked up by the next pass, which drops the part and moves on
        slowIntake.takes.single().fail(IntakeResult.PERMANENT_FAILURE)
        slowIntake.stall = false
        reader.readPersistedSessionParts()

        assertEquals(ids(partDirectory, laterPartDirectory), slowIntake.takenPartIds)
        assertDeleted(partDirectory, laterPartDirectory)
        assertTrue(errorHandler.sdkErrorMessages.last().throwable is IllegalStateException)
    }

    @Test
    fun `the session part from an interrupted intake will be retried again if it times out after its first complete intake attempt`() {
        persistTwoParts()
        slowIntake.firstWait = { throw InterruptedException() }
        val reader = createReader(slowIntake)

        // the interrupt stops the intake pass and the interrupt flag is restored on the thread
        reader.readPersistedSessionParts()
        assertTrue(Thread.interrupted())
        slowIntake.firstWait = null

        // the next intake pass times out the intake for the first time, so the part is kept
        reader.readPersistedSessionParts()
        assertEquals(ids(partDirectory), slowIntake.takenPartIds)
        assertRetained(partDirectory, laterPartDirectory)

        // the second timeout deletes it and the intake pass moves on to the later part
        slowIntake.stall = false
        reader.readPersistedSessionParts()
        assertEquals(ids(partDirectory, laterPartDirectory), slowIntake.takenPartIds)
        assertEquals(3, slowIntake.takes.first().waits)
        assertDeleted(partDirectory, laterPartDirectory)
    }

    @Test
    fun `a cancelled intake stops the intake pass and will be picked up in the next intake pass`() {
        persistTwoParts()
        slowIntake.firstWait = { throw CancellationException() }
        val reader = createReader(slowIntake)

        // the later part is not taken ahead of the cancelled one
        reader.readPersistedSessionParts()
        assertEquals(ids(partDirectory), slowIntake.takenPartIds)
        assertRetained(partDirectory, laterPartDirectory)

        slowIntake.firstWait = null
        slowIntake.stall = false
        reader.readPersistedSessionParts()
        assertEquals(ids(partDirectory, partDirectory, laterPartDirectory), slowIntake.takenPartIds)
        assertDeleted(partDirectory, laterPartDirectory)
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    /**
     * An intake service that can be configured to behave in nonstandard ways:
     *
     * - Set [stall] to true to ensure an intake never completes. Setting it to false completes the intakes right away.
     * - Set [firstWait] to run some code on the first wait of each new take.
     *
     * Every take and wait is recorded in [events].
     */
    private class SlowIntakeService : IntakeService {
        val takes: MutableList<SlowTake> = mutableListOf()
        val events: MutableList<String> = mutableListOf()
        var stall: Boolean = true
        var firstWait: (() -> Unit)? = null

        val takenPartIds: List<String>
            get() = takes.map(SlowTake::partId)

        override fun shutdown() {}

        override fun take(
            intake: Envelope<*>,
            metadata: StoredTelemetryMetadata,
            staleEntry: StoredTelemetryMetadata?,
            onStored: (() -> Unit)?,
        ): Future<IntakeResult> {
            val take = SlowTake(metadata.sessionPartId, intake, events, onStored)
            takes.add(take)
            events.add("take:${take.partId}")
            take.onNextWait = firstWait
            if (!stall) {
                take.store()
            }
            return take
        }
    }

    private class SlowTake(
        val partId: String,
        val envelope: Envelope<*>,
        private val events: MutableList<String>,
        private val onStored: (() -> Unit)?,
    ) : Future<IntakeResult> {
        var waits: Int = 0
        var onNextWait: (() -> Unit)? = null

        /**
         * The `mayInterruptIfRunning` the take was canceled with, or null if it wasn't canceled.
         */
        var cancelMayInterrupt: Boolean? = null
        private var done = false
        private var result: IntakeResult = IntakeResult.STORED

        fun store() {
            onStored?.invoke()
            done = true
        }

        fun fail(result: IntakeResult) {
            this.result = result
            done = true
        }

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            cancelMayInterrupt = mayInterruptIfRunning
            return !done
        }

        override fun isCancelled() = cancelMayInterrupt != null
        override fun isDone() = done
        override fun get() = error("the reader must always wait with a timeout")
        override fun get(timeout: Long, unit: TimeUnit): IntakeResult {
            waits++
            events.add("wait:$partId")
            val action = onNextWait
            onNextWait = null
            action?.invoke()
            if (!done) {
                throw TimeoutException("stalled")
            }
            return result
        }
    }

    private fun createReader(
        intakeService: IntakeService = this.intakeService,
        enabled: Boolean = true,
        stateRecorderEnabled: Boolean = false,
        telemetryService: InternalTelemetryService? = null,
        nativeCrashService: NativeCrashService = this.nativeCrashService,
    ) = SessionPartReader(
        sessionsDir = lazy { sessionsDir },
        directoryStore = directoryStore,
        reconstructionService = SessionReconstructionService(lazy { sessionsDir }, errorHandler),
        intakeService = intakeService,
        writeTracker = writeTracker,
        deadPartResurrector = MultiFileDeadPartResurrector(
            resurrector = SessionPartResurrector(FakeCachedLogEnvelopeStore()),
            nativeCrashServiceProvider = { nativeCrashService },
            restoreDecisionProvider = { restoreDecision },
        ),
        processIdProvider = { PROCESS_ID },
        configService = FakeConfigService(
            config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { enabled }) }),
            stateRecorderEnabled = stateRecorderEnabled,
        ),
        errorHandler = errorHandler,
        telemetryService = telemetryService,
    )

    private fun journalFile(directory: SessionPartDirectory) = File(File(sessionsDir, directory.dirName), "state_journal.pb")

    /**
     * Persists [partDirectory] with a state journal holding an opening record and two changes, and returns the length of the
     * journal before its second change.
     */
    private fun persistWithJournal(): Long {
        persist(partDirectory, span = sessionSpan(sessionPartId = partDirectory.sessionPartId))
        val file = journalFile(partDirectory)
        val writer = StateJournalWriter(FileStateJournalStorage(file))
        writer.append(StateJournalRecord.Open(0L, StateSnapshot.of(0, emptyList(), emptyList()), emptyList()))
        writer.append(StateJournalRecord.Change(1L, 1L, "network", StateValue.of("a"), emptyList()))
        val beforeSecondChange = file.length()
        writer.append(StateJournalRecord.Change(2L, 2L, "network", StateValue.of("b"), emptyList()))
        writer.close()
        return beforeSecondChange
    }

    private fun changeLogsDelivered(): List<Span?> = intakeService.getIntakes<SessionPartPayload>().map { intake ->
        intake.envelope.data.spans.orEmpty().singleOrNull { it.name == "emb-states" }
    }

    /**
     * Persists [partDirectory] and [laterPartDirectory], the later one first so that the reader has to
     * order them.
     */
    private fun persistTwoParts() {
        persist(laterPartDirectory)
        persist(partDirectory)
    }

    private fun persist(
        directory: SessionPartDirectory,
        span: Span = sessionSpan(),
        snapshots: List<Span> = emptyList(),
        writtenAtMs: Long? = null,
    ) {
        create(directory)

        val writeClock = writtenAtMs?.let { time -> Clock { time } } ?: clock
        val target = SessionPartWriteTarget(lazy { sessionsDir }, writeClock) { directory }
        SessionMetadataWriter(
            target = target,
            metadataSource = { EnvelopeMetadata(username = "fake-user") },
            resourceSource = { EnvelopeResource(appVersion = "1.0.0") },
            envelopeVersion = SESSION_ENVELOPE_VERSION,
            envelopeType = SESSION_ENVELOPE_TYPE,
            sharedLibSymbolMappingSource = { null },
            errorHandler = errorHandler,
        ).write()
        CompletedSpansWriter(target, errorHandler).write(listOf(span))
        if (snapshots.isNotEmpty()) {
            SpanSnapshotsWriter(target, errorHandler).write(snapshots)
        }
    }

    /**
     * Creates the directory via the store, then drains the worker so the work has completed.
     */
    private fun create(directory: SessionPartDirectory) {
        directoryStore.create(directory)
        executor.runCurrentlyBlocked()
    }

    private fun intakesAttempted(): List<String> = intakeService.intakeList.map { it.metadata.sessionPartId }

    /**
     * Exactly [directories] are still stored, both in the store's index and on disk.
     */
    private fun assertRetained(vararg directories: SessionPartDirectory) {
        assertEquals(directories.toSet(), directoryStore.storedDirectories().toSet())
        assertEquals(directories.map(SessionPartDirectory::dirName).toSet(), sessionsDir.list()?.toSet() ?: emptySet<String>())
    }

    private fun assertDeleted(vararg directories: SessionPartDirectory) {
        val stored = directoryStore.storedDirectories().toSet()
        val onDisk = sessionsDir.list()?.toSet() ?: emptySet<String>()
        directories.forEach { directory ->
            assertTrue(directory !in stored)
            assertTrue(directory.dirName !in onDisk)
        }
    }

    /**
     * Nothing reached intake, and every session part is still on disk: nothing was delivered, so
     * nothing may have been deleted.
     */
    private fun assertNothingDelivered(retained: List<SessionPartDirectory>) {
        assertEquals(emptyList<Any>(), intakeService.intakeList)
        assertEquals(emptyList<Any>(), intakeService.cacheList)
        assertRetained(*retained.toTypedArray())
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    /**
     * Makes the user session the test parts belong to one this launch terminated.
     */
    private fun terminateUserSession() {
        restoreDecision = UserSessionRestoreDecision.Terminated(
            userSessionId = partDirectory.userSessionId,
            backgroundOnly = false,
            reason = TERMINATION_REASON,
        )
    }

    /**
     * Writes a journal with an opening record and one change of the network to "a" into [directory], and returns its file.
     */
    private fun writeJournalWithOneChange(directory: SessionPartDirectory): File {
        val journal = journalFile(directory)
        StateJournalWriter(FileStateJournalStorage(journal)).apply {
            append(StateJournalRecord.Open(0L, StateSnapshot.of(0, emptyList(), emptyList()), emptyList()))
            append(StateJournalRecord.Change(1L, 1L, "network", StateValue.of("a"), emptyList()))
            close()
        }
        return journal
    }

    private fun nativeCrash(sessionPartId: String) = NativeCrashData(
        nativeCrashId = "crash-$sessionPartId",
        sessionPartId = sessionPartId,
        userSessionId = partDirectory.userSessionId,
        timestamp = FakeClock.DEFAULT_FAKE_CURRENT_TIME,
        crash = "crash",
        symbols = null,
    )

    @Suppress("UNCHECKED_CAST")
    private fun Envelope<*>.sessionPartAttribute(key: String): String? =
        (this as Envelope<SessionPartPayload>).getSessionPartSpan()?.attributes?.findAttributeValue(key)
}
