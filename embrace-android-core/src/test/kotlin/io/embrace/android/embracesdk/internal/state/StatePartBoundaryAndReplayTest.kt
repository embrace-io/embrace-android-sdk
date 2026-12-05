package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeCachedLogEnvelopeStore
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeEnvelopeMetadataSource
import io.embrace.android.embracesdk.fakes.FakeEnvelopeResourceSource
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeIntakeService
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeNativeCrashService
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.envelope.session.SESSION_ENVELOPE_TYPE
import io.embrace.android.embracesdk.internal.envelope.session.SESSION_ENVELOPE_VERSION
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.resurrection.MultiFileDeadPartResurrector
import io.embrace.android.embracesdk.internal.resurrection.SessionPartReader
import io.embrace.android.embracesdk.internal.resurrection.SessionPartResurrector
import io.embrace.android.embracesdk.internal.session.orchestrator.SessionPartWriterImpl
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadataWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectoryStore
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTracker
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.journal.JournalChangeData
import io.embrace.android.embracesdk.internal.state.journal.JournalOpenData
import io.embrace.android.embracesdk.internal.state.journal.StateJournalLifecycle
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecordHandle
import io.embrace.android.embracesdk.internal.state.journal.StateJournalSink
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal class StatePartBoundaryAndReplayTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val clock = FakeClock(1_700_000_000_000L)

    @Test
    fun `recorder throw at part transition does not stop part change and tracks error and stop`() {
        val sessionsDir = tempFolder.newFolder("sessions")
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val telemetry = FakeInternalTelemetryService()
        val executor = BlockingScheduledExecutorService(clock, blockingMode = false)
        val worker = BackgroundWorker(executor)
        val configService = FakeConfigService(
            config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) }),
            stateV2ActiveOverride = true,
        )
        var writesCompleteCount = 0
        val throwingLifecycle = object : StateJournalLifecycle {
            private var openCalls = 0
            override fun openJournal(sink: StateJournalSink, partStartTimeMs: Long) {
                openCalls++
                if (openCalls == 1) {
                    sink.enqueueOpen(JournalOpenData("proc", 0L, partStartTimeMs, emptyList(), emptyMap()))
                }
            }

            override fun rotateJournal(nextSink: StateJournalSink, nextPartStartTimeMs: Long) {
                error("recorder boom")
            }

            override fun closeJournal() {
                error("close boom")
            }
        }
        val writer = SessionPartWriterImpl(
            sessionsDir = lazy { sessionsDir },
            worker = worker,
            configService = configService,
            uuidSource = TestUuidSource(),
            clock = clock,
            errorHandler = errorHandler,
            resourceSource = FakeEnvelopeResourceSource(),
            metadataSource = FakeEnvelopeMetadataSource(),
            currentSessionPartSpan = FakeCurrentSessionPartSpan(),
            inFlightSpanSource = { emptyList() },
            telemetryService = telemetry,
            onWritesComplete = { writesCompleteCount++ },
            stateJournalLifecycle = throwingLifecycle,
        )

        // Part start makes no file calls on the calling thread; files appear only once the worker runs
        executor.blockingMode = true
        writer.onSessionPartStarted(clock.now(), "usid-1", "part-1")
        assertTrue(sessionsDir.listFiles().orEmpty().isEmpty())
        executor.blockingMode = false
        executor.runCurrentlyBlocked()
        assertTrue(sessionsDir.listFiles().orEmpty().isNotEmpty())

        writer.onSessionPartEnded("part-1", crashing = false, mayStartNextPart = true)
        writer.onSessionPartStarted(clock.now() + 100L, "usid-1", "part-2")

        assertEquals(1, writesCompleteCount)
        assertEquals(
            SdkErrorType.StateJournalLifecycleFail.toString(),
            errorHandler.sdkErrorMessages.single().msg,
        )
        // Both the unclosed previous part and the failed-to-start new part counted stop once each
        assertEquals(
            2,
            telemetry.appliedLimits.count {
                it == (StateV2Constants.LIMIT_JOURNAL_STOPPED to AppliedLimitType.DROP)
            },
        )
        // Ended part-1 journal has no close (truncated), and part-2 has no journal file at all
        val part1Folder = sessionsDir.listFiles().orEmpty().single { it.name.contains("part-1") }
        val part2Folder = sessionsDir.listFiles().orEmpty().single { it.name.contains("part-2") }
        val part1Dir = checkNotNull(SessionPartDirectory.fromDirName(part1Folder.name))
        val part1Read = io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService(
            lazy { sessionsDir },
            errorHandler,
        ).readStateJournal(part1Dir)
        val part1Decoded = (part1Read as io.embrace.android.embracesdk.internal.session.persistence.StateJournalReadResult.Read).journal
        assertNull(part1Decoded.close)
        assertTrue(part1Decoded.isTruncated)
        assertFalse(File(part2Folder, "state_journal.pb").exists())
    }

    @Test
    fun `lifecycle throw after opening record is queued keeps opening without stop record and reads back truncated`() {
        val sessionsDir = tempFolder.newFolder("sessions-throw-after-open")
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val telemetry = FakeInternalTelemetryService()
        // Keep worker blocked during open so the opening record is still queued when the lifecycle throws
        val executor = BlockingScheduledExecutorService(clock, blockingMode = true)
        val worker = BackgroundWorker(executor)
        val configService = FakeConfigService(
            config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) }),
            stateV2ActiveOverride = true,
        )
        var capturedSink: StateJournalSink? = null
        val throwAfterOpenLifecycle = object : StateJournalLifecycle {
            override fun openJournal(sink: StateJournalSink, partStartTimeMs: Long) {
                capturedSink = sink
                sink.enqueueOpen(
                    JournalOpenData(
                        processIdentifier = "proc-1",
                        initialSeq = 5L,
                        partStartTimeMs = partStartTimeMs,
                        initialValues = listOf(io.embrace.android.embracesdk.internal.state.StateEntry("network", "wifi", false)),
                        notInSessionCounts = emptyMap(),
                    ),
                )
                error("post-open throw")
            }

            override fun rotateJournal(nextSink: StateJournalSink, nextPartStartTimeMs: Long) {}
            override fun closeJournal() {}
        }
        val writer = SessionPartWriterImpl(
            sessionsDir = lazy { sessionsDir },
            worker = worker,
            configService = configService,
            uuidSource = TestUuidSource(),
            clock = clock,
            errorHandler = errorHandler,
            resourceSource = FakeEnvelopeResourceSource(),
            metadataSource = FakeEnvelopeMetadataSource(),
            currentSessionPartSpan = FakeCurrentSessionPartSpan(),
            inFlightSpanSource = { emptyList() },
            telemetryService = telemetry,
            onWritesComplete = {},
            stateJournalLifecycle = throwAfterOpenLifecycle,
        )

        writer.onSessionPartStarted(clock.now(), "usid-1", "part-post-open")
        val sink = checkNotNull(capturedSink)
        // Further records are refused immediately while the already-queued opening still drains
        assertTrue(sink.isStopped)
        assertNull(
            sink.enqueueChange(
                io.embrace.android.embracesdk.internal.state.journal.JournalChangeData(
                    seq = 6L,
                    timestampMs = clock.now(),
                    stateName = "network",
                    newValue = "none",
                    isSystem = false,
                    attributes = emptyMap(),
                ),
            ),
        )
        writer.onSessionPartEnded("part-post-open", crashing = false, mayStartNextPart = false)
        executor.blockingMode = false
        executor.runCurrentlyBlocked()

        assertEquals(
            SdkErrorType.StateJournalLifecycleFail.toString(),
            errorHandler.sdkErrorMessages.single().msg,
        )
        assertEquals(
            1,
            telemetry.appliedLimits.count {
                it == (StateV2Constants.LIMIT_JOURNAL_STOPPED to AppliedLimitType.DROP)
            },
        )
        val partFolder = sessionsDir.listFiles().orEmpty().single { it.name.contains("part-post-open") }
        val partDir = checkNotNull(SessionPartDirectory.fromDirName(partFolder.name))
        val read = io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService(
            lazy { sessionsDir },
            errorHandler,
        ).readStateJournal(partDir)
        val decoded = (read as io.embrace.android.embracesdk.internal.session.persistence.StateJournalReadResult.Read).journal
        assertEquals(5L, decoded.open.initialSeq)
        assertNull(decoded.close)
        assertTrue(decoded.isTruncated)
        assertFalse(decoded.showsStopped)
        assertTrue(decoded.staleStates.isEmpty())
        assertTrue(decoded.changes.isEmpty())

        val builtSpan = checkNotNull(
            io.embrace.android.embracesdk.internal.session.persistence.StateChangeLogSpanBuilder.build(
                decoded,
                sessionSpan(spanId = "span-post-open", processId = "proc-1", partId = "part-post-open"),
            ),
        )
        assertEquals(Span.Status.ERROR, builtSpan.status)
        assertEquals("true", builtSpan.attributes?.firstOrNull { it.key == StateV2Constants.ATTR_TRUNCATED }?.data)
        assertEquals("5", builtSpan.attributes?.firstOrNull { it.key == StateV2Constants.ATTR_INITIAL_SEQ }?.data)
    }

    @Test
    fun `replay emitter counts failed emit tracks error and continues with subsequent events`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val telemetry = FakeInternalTelemetryService()
        val executor = BlockingScheduledExecutorService(clock, blockingMode = false)
        val worker = BackgroundWorker(executor)
        val emittedNames = mutableListOf<String?>()
        var failFirst = true
        val flakeyLogger = object : Logger {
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
                if (failFirst) {
                    failFirst = false
                    error("emit failed")
                }
                emittedNames.add(eventName)
            }
        }
        val emitter = StateReplayEmitter(
            worker = worker,
            loggerProvider = { flakeyLogger },
            processIdentifierProvider = { "proc-1" },
            renderingProvider = { StateRendering.ASSOCIATION },
            clock = clock,
            errorHandler = errorHandler,
            telemetryService = telemetry,
        )

        val h1 = StateJournalRecordHandle().apply { markWritten() }
        val h2 = StateJournalRecordHandle().apply { markWritten() }
        val snap = StateSnapshot(1L, clock.now(), arrayOf(StateEntry("network", "wifi", false)))
        emitter.enqueueSnapshot(clock.now(), snap, h1)
        emitter.enqueueChange(
            JournalChangeData(2L, clock.now(), "network", "none", false, emptyMap()),
            StateSnapshot(2L, clock.now(), arrayOf(StateEntry("network", "none", false))),
            StateEntry("network", "wifi", false),
            h2,
        )

        assertEquals(listOf(StateV2Constants.EVENT_NAME_CHANGE), emittedNames)
        assertEquals(SdkErrorType.StateReplayEmitFail.toString(), errorHandler.sdkErrorMessages.single().msg)
        assertEquals(1, telemetry.appliedLimits.count { it == (StateV2Constants.LIMIT_CHANGE_EVENT to AppliedLimitType.DROP) })
    }

    @Test
    fun `dead part with no session span uses journal process id to stamp native crash and deletes part`() {
        val env = ReaderEnv(tempFolder.newFolder("s1"), clock)
        val partDir = SessionPartDirectory(clock.now(), "uuid-1", "usid-1", "part-spanless")
        env.writePartFiles(
            dir = partDir,
            completedSpans = emptyList(),
            snapshots = emptyList(),
            journalProcessId = "dead-proc",
            journalValues = listOf(StateEntry("network", "none", false)),
        )
        env.nativeCrashService.addNativeCrashData(
            NativeCrashData("crash-1", "part-spanless", "usid-1", clock.now(), "dump", null),
        )

        env.reader.readPersistedSessionParts(performingResurrection = false)

        assertTrue(env.intakeService.getIntakes<SessionPartPayload>().isEmpty())
        assertEquals(1, env.nativeCrashService.nativeCrashesSent.size)
        val sentStamp = env.nativeCrashService.deadProcessStatesSent.single()
        assertNotNull(sentStamp)
        assertEquals("none", sentStamp?.entries?.single()?.value)
        assertTrue(env.nativeCrashService.getNativeCrashes().isEmpty())
        assertFalse(File(env.sessionsDir, partDir.dirName).exists())
    }

    @Test
    fun `dead part with two distinct session spans stamps crash from completed span and deletes part`() {
        val env = ReaderEnv(tempFolder.newFolder("s2"), clock)
        val partDir = SessionPartDirectory(clock.now(), "uuid-2", "usid-2", "part-twospan")
        val completed = sessionSpan(spanId = "span-1", processId = "dead-proc", partId = "part-twospan")
        val inProgress = sessionSpan(spanId = "span-2", processId = "dead-proc", partId = "part-twospan")
        env.writePartFiles(
            dir = partDir,
            completedSpans = listOf(completed),
            snapshots = listOf(inProgress),
            journalProcessId = "dead-proc",
            journalValues = listOf(StateEntry("power", "low", false)),
        )
        env.nativeCrashService.addNativeCrashData(
            NativeCrashData("crash-2", "part-twospan", "usid-2", clock.now(), "dump", null),
        )

        env.reader.readPersistedSessionParts(performingResurrection = true)

        assertTrue(env.intakeService.getIntakes<SessionPartPayload>().isEmpty())
        assertEquals(1, env.nativeCrashService.nativeCrashesSent.size)
        val sentStamp = env.nativeCrashService.deadProcessStatesSent.single()
        assertEquals("low", sentStamp?.entries?.single()?.value)
        assertFalse(File(env.sessionsDir, partDir.dirName).exists())
    }

    @Test
    fun `dead part with no process on span or journal sends crash without process identifier`() {
        val env = ReaderEnv(tempFolder.newFolder("s3"), clock)
        val partDir = SessionPartDirectory(clock.now(), "uuid-3", "usid-3", "part-noproc")
        val span = sessionSpan(spanId = "span-3", processId = null, partId = "part-noproc")
        env.writePartFiles(
            dir = partDir,
            completedSpans = emptyList(),
            snapshots = listOf(span),
            journalProcessId = "",
            journalValues = listOf(StateEntry("network", "wifi", false)),
        )
        env.nativeCrashService.addNativeCrashData(
            NativeCrashData("crash-3", "part-noproc", "usid-3", clock.now(), "dump", null),
        )

        env.reader.readPersistedSessionParts(performingResurrection = true)

        assertEquals(1, env.intakeService.getIntakes<SessionPartPayload>().size)
        assertEquals(1, env.nativeCrashService.nativeCrashesSent.size)
        // Running launch's process ID must never be stamped onto the dead process's crash with v2 on
        val sentMetadata = env.nativeCrashService.nativeCrashMetadataSent.single()
        assertFalse(sentMetadata.containsKey(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER))
        assertEquals("wifi", env.nativeCrashService.deadProcessStatesSent.single()?.entries?.single()?.value)
    }

    @Test
    fun `dead part with no process on span takes journal process when v2 on and running process when v2 off`() {
        // 1. With v2 ON and journal opening naming a process: takes journal's process identifier and stamp
        val envV2 = ReaderEnv(tempFolder.newFolder("s5-v2"), clock, stateV2Active = true)
        val dirV2 = SessionPartDirectory(clock.now(), "uuid-5a", "usid-5a", "part-jproc")
        envV2.writePartFiles(
            dir = dirV2,
            completedSpans = emptyList(),
            snapshots = listOf(sessionSpan(spanId = "span-5a", processId = null, partId = "part-jproc")),
            journalProcessId = "dead-proc-from-journal",
            journalValues = listOf(StateEntry("network", "wifi", false)),
        )
        envV2.nativeCrashService.addNativeCrashData(
            NativeCrashData("crash-5a", "part-jproc", "usid-5a", clock.now(), "dump", null),
        )
        envV2.reader.readPersistedSessionParts(performingResurrection = false)
        assertEquals(1, envV2.nativeCrashService.nativeCrashesSent.size)
        assertEquals(
            "dead-proc-from-journal",
            envV2.nativeCrashService.nativeCrashMetadataSent.single()[EmbSessionAttributes.EMB_PROCESS_IDENTIFIER],
        )
        assertEquals("wifi", envV2.nativeCrashService.deadProcessStatesSent.single()?.entries?.single()?.value)

        // 2. With v2 OFF: dead part whose span names no process names the reading launch and carries no state stamp
        val envV1 = ReaderEnv(tempFolder.newFolder("s5-v1"), clock, stateV2Active = false)
        val dirV1 = SessionPartDirectory(clock.now(), "uuid-5b", "usid-5b", "part-v1-noproc")
        envV1.writePartFiles(
            dir = dirV1,
            completedSpans = emptyList(),
            snapshots = listOf(sessionSpan(spanId = "span-5b", processId = null, partId = "part-v1-noproc")),
            journalProcessId = "dead-proc-ignored",
            journalValues = listOf(StateEntry("network", "wifi", false)),
        )
        envV1.nativeCrashService.addNativeCrashData(
            NativeCrashData("crash-5b", "part-v1-noproc", "usid-5b", clock.now(), "dump", null),
        )
        envV1.reader.readPersistedSessionParts(performingResurrection = true)
        assertEquals(1, envV1.nativeCrashService.nativeCrashesSent.size)
        assertEquals(
            "running-proc",
            envV1.nativeCrashService.nativeCrashMetadataSent.single()[EmbSessionAttributes.EMB_PROCESS_IDENTIFIER],
        )
        assertNull(envV1.nativeCrashService.deadProcessStatesSent.single())

        // 3. With v2 ON: empty string "" as emb.process_identifier on span names no process (falls back to journal or none)
        val envEmptySpanProc = ReaderEnv(tempFolder.newFolder("s5-empty-span"), clock, stateV2Active = true)
        val dirEmptyA = SessionPartDirectory(clock.now(), "uuid-5c", "usid-5c", "part-empty-span-jproc")
        envEmptySpanProc.writePartFiles(
            dir = dirEmptyA,
            completedSpans = emptyList(),
            snapshots = listOf(sessionSpan(spanId = "span-5c", processId = "", partId = "part-empty-span-jproc")),
            journalProcessId = "dead-proc-fallback",
            journalValues = listOf(StateEntry("network", "wifi", false)),
        )
        envEmptySpanProc.nativeCrashService.addNativeCrashData(
            NativeCrashData("crash-5c", "part-empty-span-jproc", "usid-5c", clock.now(), "dump", null),
        )
        envEmptySpanProc.reader.readPersistedSessionParts(performingResurrection = false)
        assertEquals(
            "dead-proc-fallback",
            envEmptySpanProc.nativeCrashService.nativeCrashMetadataSent.single()[EmbSessionAttributes.EMB_PROCESS_IDENTIFIER],
        )

        val envBothEmpty = ReaderEnv(tempFolder.newFolder("s5-both-empty"), clock, stateV2Active = true)
        val dirEmptyB = SessionPartDirectory(clock.now(), "uuid-5d", "usid-5d", "part-both-empty-proc")
        envBothEmpty.writePartFiles(
            dir = dirEmptyB,
            completedSpans = emptyList(),
            snapshots = listOf(sessionSpan(spanId = "span-5d", processId = "", partId = "part-both-empty-proc")),
            journalProcessId = "",
            journalValues = listOf(StateEntry("network", "wifi", false)),
        )
        envBothEmpty.nativeCrashService.addNativeCrashData(
            NativeCrashData("crash-5d", "part-both-empty-proc", "usid-5d", clock.now(), "dump", null),
        )
        envBothEmpty.reader.readPersistedSessionParts(performingResurrection = true)
        assertFalse(
            envBothEmpty.nativeCrashService.nativeCrashMetadataSent.single()
                .containsKey(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER),
        )

        // 4. Truncated version header [0x08] is not counted as unread; non-version leading byte [0x12] is counted once and not tracked
        val envVersion = ReaderEnv(tempFolder.newFolder("s5-ver-count"), clock, stateV2Active = true)
        val dirTruncVer = SessionPartDirectory(clock.now(), "uuid-5e", "usid-5e", "part-trunc-ver")
        envVersion.writePartFiles(
            dir = dirTruncVer,
            completedSpans = listOf(sessionSpan(spanId = "span-5e", processId = "dead-proc", partId = "part-trunc-ver")),
            snapshots = emptyList(),
            journalProcessId = "dead-proc",
            journalValues = emptyList(),
        )
        File(File(envVersion.sessionsDir, dirTruncVer.dirName), "state_journal.pb").writeBytes(byteArrayOf(0x08))
        envVersion.reader.readPersistedSessionParts(performingResurrection = true)
        assertEquals(
            0,
            envVersion.telemetry.appliedLimits.count { it == (StateV2Constants.LIMIT_JOURNAL_UNREAD to AppliedLimitType.DROP) },
        )
        assertTrue(envVersion.errorHandler.sdkErrorMessages.isEmpty())

        val envNonVer = ReaderEnv(tempFolder.newFolder("s5-non-ver"), clock, stateV2Active = true)
        val dirNonVer = SessionPartDirectory(clock.now() + 1L, "uuid-5f", "usid-5f", "part-non-ver")
        envNonVer.writePartFiles(
            dir = dirNonVer,
            completedSpans = listOf(sessionSpan(spanId = "span-5f", processId = "dead-proc", partId = "part-non-ver")),
            snapshots = emptyList(),
            journalProcessId = "dead-proc",
            journalValues = emptyList(),
        )
        File(File(envNonVer.sessionsDir, dirNonVer.dirName), "state_journal.pb").writeBytes(byteArrayOf(0x12))
        envNonVer.reader.readPersistedSessionParts(performingResurrection = true)
        assertEquals(
            1,
            envNonVer.telemetry.appliedLimits.count { it == (StateV2Constants.LIMIT_JOURNAL_UNREAD to AppliedLimitType.DROP) },
        )
        assertTrue(envNonVer.errorHandler.sdkErrorMessages.isEmpty())

        // 5. Mid-later-record read failure and dropped close deliver truncated without counting state_journal_stopped
        val envMidFail = ReaderEnv(tempFolder.newFolder("s5-mid-fail"), clock, stateV2Active = true)
        val dirMidFail = SessionPartDirectory(clock.now() + 2L, "uuid-5g", "usid-5g", "part-mid-fail")
        envMidFail.writePartFiles(
            dir = dirMidFail,
            completedSpans = listOf(sessionSpan(spanId = "span-5g", processId = "dead-proc", partId = "part-mid-fail")),
            snapshots = emptyList(),
            journalProcessId = "dead-proc",
            journalValues = listOf(StateEntry("network", "wifi", false)),
        )
        // Malformed wire type after valid change record causes a mid-later-record read failure
        File(File(envMidFail.sessionsDir, dirMidFail.dirName), "state_journal.pb").appendBytes(byteArrayOf(0x13))
        envMidFail.nativeCrashService.addNativeCrashData(
            NativeCrashData("crash-5g", "part-mid-fail", "usid-5g", clock.now(), "dump", null),
        )
        envMidFail.reader.readPersistedSessionParts(performingResurrection = true)
        val midFailSpan = envMidFail.intakeService.getIntakes<SessionPartPayload>().single()
            .envelope.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
        assertEquals(Span.Status.ERROR, midFailSpan.status)
        assertEquals("true", midFailSpan.attributes?.firstOrNull { it.key == StateV2Constants.ATTR_TRUNCATED }?.data)
        assertEquals(
            1,
            envMidFail.telemetry.appliedLimits.count {
                it == (StateV2Constants.LIMIT_JOURNAL_UNREAD to AppliedLimitType.DROP)
            },
        )
        assertEquals(
            0,
            envMidFail.telemetry.appliedLimits.count {
                it == (StateV2Constants.LIMIT_JOURNAL_STOPPED to AppliedLimitType.DROP)
            },
        )
        assertEquals(setOf("network"), envMidFail.nativeCrashService.deadProcessStatesSent.single()?.staleStates)

        val envDroppedClose = ReaderEnv(tempFolder.newFolder("s5-drop-close"), clock, stateV2Active = true)
        val dirDropClose = SessionPartDirectory(clock.now() + 3L, "uuid-5h", "usid-5h", "part-drop-close")
        envDroppedClose.writePartFiles(
            dir = dirDropClose,
            completedSpans = listOf(sessionSpan(spanId = "span-5h", processId = "dead-proc", partId = "part-drop-close")),
            snapshots = emptyList(),
            journalProcessId = "dead-proc",
            journalValues = listOf(StateEntry("state-a", "a1", false), StateEntry("state-b", "b1", false)),
            journalLimits = listOf(
                io.embrace.android.embracesdk.internal.state.journal.JournalLimitData("state-a", 1, 3L, clock.now()),
            ),
        )
        // Corrupt record in place of close, with no stop record: state-a marked stale for limit, state-b not marked for stop
        File(File(envDroppedClose.sessionsDir, dirDropClose.dirName), "state_journal.pb")
            .appendBytes(byteArrayOf(0x12, 0x01, 0x0E))
        envDroppedClose.nativeCrashService.addNativeCrashData(
            NativeCrashData("crash-5h", "part-drop-close", "usid-5h", clock.now(), "dump", null),
        )
        envDroppedClose.reader.readPersistedSessionParts(performingResurrection = true)
        val dropCloseSpan = envDroppedClose.intakeService.getIntakes<SessionPartPayload>().single()
            .envelope.data.spans.orEmpty().single { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME }
        assertEquals(Span.Status.ERROR, dropCloseSpan.status)
        assertEquals("true", dropCloseSpan.attributes?.firstOrNull { it.key == StateV2Constants.ATTR_TRUNCATED }?.data)
        assertEquals(
            0,
            envDroppedClose.telemetry.appliedLimits.count {
                it == (StateV2Constants.LIMIT_JOURNAL_UNREAD to AppliedLimitType.DROP)
            },
        )
        assertEquals(
            0,
            envDroppedClose.telemetry.appliedLimits.count {
                it == (StateV2Constants.LIMIT_JOURNAL_STOPPED to AppliedLimitType.DROP)
            },
        )
        assertEquals(
            SdkErrorType.StateJournalDecodeFail.toString(),
            envDroppedClose.errorHandler.sdkErrorMessages.single().msg,
        )
        assertEquals(setOf("state-a"), envDroppedClose.nativeCrashService.deadProcessStatesSent.single()?.staleStates)
    }

    @Test
    fun `empty part id on span or crash never matches and suppresses change log and unread count`() {
        val env = ReaderEnv(tempFolder.newFolder("s6-empty"), clock, stateV2Active = true)
        val partDir = SessionPartDirectory(clock.now(), "uuid-6", "usid-6", "part-folder-6")
        val spanWithEmptyId = sessionSpan(spanId = "span-6", processId = "dead-proc", partId = "")
        env.writePartFiles(
            dir = partDir,
            completedSpans = emptyList(),
            snapshots = listOf(spanWithEmptyId),
            journalProcessId = "dead-proc",
            journalValues = listOf(StateEntry("network", "wifi", false)),
        )
        // Corrupt the journal version header to verify unread count is suppressed when partId is empty
        File(File(env.sessionsDir, partDir.dirName), "state_journal.pb").writeBytes(byteArrayOf(0x08, 99))

        env.nativeCrashService.addNativeCrashData(
            NativeCrashData("crash-empty", "", "usid-6", clock.now(), "dump", null),
        )
        env.reader.readPersistedSessionParts(performingResurrection = true)

        assertEquals(1, env.intakeService.getIntakes<SessionPartPayload>().size)
        val delivered = env.intakeService.getIntakes<SessionPartPayload>().single().envelope.data.spans.orEmpty()
        assertNull(delivered.firstOrNull { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME })
        assertTrue(env.nativeCrashService.nativeCrashesSent.isEmpty())
        assertEquals(
            0,
            env.telemetry.appliedLimits.count {
                it == (StateV2Constants.LIMIT_JOURNAL_UNREAD to AppliedLimitType.DROP)
            },
        )
    }

    @Test
    fun `change log build failure counts unread once tracks once and keeps dead crash stamp and end seq`() {
        val env = ReaderEnv(
            sessionsDir = tempFolder.newFolder("s4"),
            clock = clock,
            changeLogSpanBuilder = { _, _ -> error("build failed") },
        )
        val partDir = SessionPartDirectory(clock.now(), "uuid-4", "usid-4", "part-buildfail")
        val span = sessionSpan(spanId = "span-4", processId = "dead-proc", partId = "part-buildfail")
        env.writePartFiles(
            dir = partDir,
            completedSpans = emptyList(),
            snapshots = listOf(span),
            journalProcessId = "dead-proc",
            journalValues = listOf(StateEntry("network", "wan", false)),
        )
        env.nativeCrashService.addNativeCrashData(
            NativeCrashData("crash-4", "part-buildfail", "usid-4", clock.now(), "dump", null),
        )

        env.reader.readPersistedSessionParts(performingResurrection = true)

        val delivered = env.intakeService.getIntakes<SessionPartPayload>().single().envelope.data.spans.orEmpty()
        assertNull(delivered.firstOrNull { it.name == StateV2Constants.CHANGE_LOG_SPAN_NAME })
        val resurrectedSession = delivered.single { it.spanId == "span-4" }
        assertEquals(
            "1",
            resurrectedSession.attributes?.firstOrNull { it.key == StateV2Constants.ATTR_END_SEQ }?.data,
        )
        assertEquals("wan", env.nativeCrashService.deadProcessStatesSent.single()?.entries?.single()?.value)
        assertEquals(
            1,
            env.telemetry.appliedLimits.count {
                it == (StateV2Constants.LIMIT_JOURNAL_UNREAD to AppliedLimitType.DROP)
            },
        )
        assertEquals(SdkErrorType.StateChangeLogBuildFail.toString(), env.errorHandler.sdkErrorMessages.single().msg)
    }

    private fun sessionSpan(spanId: String, processId: String?, partId: String): Span = Span(
        traceId = "11111111111111111111111111111111",
        spanId = spanId,
        name = "emb-session",
        startTimeNanos = 1_700_000_000_000_000_000L,
        endTimeNanos = 1_700_000_001_000_000_000L,
        status = Span.Status.UNSET,
        attributes = listOfNotNull(
            Attribute("emb.type", "ux.session"),
            Attribute(EmbSessionAttributes.EMB_STATE, "foreground"),
            Attribute(EmbSessionAttributes.EMB_SESSION_PART_ID, partId),
            processId?.let { Attribute(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER, it) },
        ),
    )

    private class ReaderEnv(
        val sessionsDir: File,
        val clock: FakeClock,
        stateV2Active: Boolean = true,
        changeLogSpanBuilder: (
            io.embrace.android.embracesdk.internal.session.persistence.DecodedStateJournal,
            Span,
        ) -> Span? = io.embrace.android.embracesdk.internal.session.persistence.StateChangeLogSpanBuilder::build,
    ) {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val telemetry = FakeInternalTelemetryService()
        val intakeService = FakeIntakeService()
        val nativeCrashService = FakeNativeCrashService()
        val cachedLogEnvelopeStore = FakeCachedLogEnvelopeStore()
        val executor = BlockingScheduledExecutorService(clock, blockingMode = false)
        val worker = BackgroundWorker(executor)
        val directoryStore = SessionPartDirectoryStore(lazy { sessionsDir }, worker, clock, errorHandler)
        val configService = FakeConfigService(
            config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) }),
            stateV2ActiveOverride = stateV2Active,
        )
        val reader = SessionPartReader(
            sessionsDir = lazy { sessionsDir },
            directoryStore = directoryStore,
            reconstructionService = SessionReconstructionService(lazy { sessionsDir }, errorHandler),
            intakeService = intakeService,
            writeTracker = SessionPartWriteTracker(),
            deadPartResurrector = MultiFileDeadPartResurrector(
                resurrector = SessionPartResurrector(cachedLogEnvelopeStore),
                nativeCrashServiceProvider = { nativeCrashService },
                restoreDecisionProvider = { null },
                cachedLogEnvelopeStore = cachedLogEnvelopeStore,
            ),
            processIdProvider = { "running-proc" },
            configService = configService,
            errorHandler = errorHandler,
            telemetryService = telemetry,
            changeLogSpanBuilder = changeLogSpanBuilder,
        )

        fun writePartFiles(
            dir: SessionPartDirectory,
            completedSpans: List<Span>,
            snapshots: List<Span>,
            journalProcessId: String,
            journalValues: List<StateEntry>,
            journalLimits: List<io.embrace.android.embracesdk.internal.state.journal.JournalLimitData> = emptyList(),
        ) {
            File(sessionsDir, dir.dirName).mkdirs()
            val target = SessionPartWriteTarget(lazy { sessionsDir }, clock) { dir }
            SessionMetadataWriter(
                target = target,
                metadataSource = { EnvelopeMetadata() },
                resourceSource = { EnvelopeResource() },
                envelopeVersion = SESSION_ENVELOPE_VERSION,
                envelopeType = SESSION_ENVELOPE_TYPE,
                sharedLibSymbolMappingSource = { null },
                errorHandler = errorHandler,
            ).write()
            if (completedSpans.isNotEmpty()) {
                val cw = CompletedSpansWriter(target, errorHandler)
                cw.write(completedSpans)
                cw.close()
            }
            if (snapshots.isNotEmpty()) {
                SpanSnapshotsWriter(target, errorHandler).write(snapshots)
            }
            val jw = StateJournalWriter(target, worker, errorHandler, telemetry)
            jw.enqueueOpen(JournalOpenData(journalProcessId, 0L, clock.now(), emptyList(), emptyMap()))
            journalValues.forEachIndexed { idx, entry ->
                jw.enqueueChange(
                    JournalChangeData((idx + 1).toLong(), clock.now(), entry.name, entry.value, entry.isSystem, emptyMap()),
                )
            }
            journalLimits.forEach { jw.enqueueLimit(it) }
            jw.closeFile()
        }
    }
}
