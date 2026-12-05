package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.state.journal.JournalChangeData
import io.embrace.android.embracesdk.internal.state.journal.JournalCloseData
import io.embrace.android.embracesdk.internal.state.journal.JournalLimitData
import io.embrace.android.embracesdk.internal.state.journal.JournalOpenData
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecordHandle
import io.embrace.android.embracesdk.internal.state.journal.StateJournalSink
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StateRecorderTest {

    private val clock = FakeClock(1_700_000_000_000L)
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private val telemetry = FakeInternalTelemetryService()
    private val eventBus = EventBus(errorHandler)

    @Test
    fun `64 snapshot window resolves exact past times ties and evicts empty snapshot after 64 changes`() {
        val recorder = StateRecorder(
            clock = clock,
            processIdentifierProvider = { "proc-1" },
            telemetryService = telemetry,
            errorHandler = errorHandler,
        ).also { it.subscribe(eventBus) }

        val decl = StateDeclaration("network", 100)
        eventBus.emit(StateBusKeys.DECLARATION, decl)

        val beforeFirstMs = clock.now()
        assertEquals(0L, recorder.snapshotAt(beforeFirstMs)?.seq)

        clock.tick(10L)
        val t1 = clock.now()
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(decl, "v1", false, t1))
        // Two changes in the same millisecond: tie resolves to the later one
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(decl, "v2", false, t1))
        assertEquals(2L, recorder.snapshotAt(t1)?.seq)
        assertEquals(0L, recorder.snapshotAt(beforeFirstMs)?.seq)

        // Advance past 64 total changes (changes 3..64 push seq=0 out of the 64-entry window)
        for (i in 3..64) {
            clock.tick(1L)
            eventBus.emit(StateBusKeys.UPDATE, StateUpdate(decl, "v$i", false, clock.now()))
        }
        assertNull(recorder.snapshotAt(beforeFirstMs))
        assertEquals(2L, recorder.snapshotAt(t1)?.seq)

        // 65th change evicts seq=1 (at t1), 66th evicts seq=2 (also at t1)
        clock.tick(1L)
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(decl, "v65", false, clock.now()))
        clock.tick(1L)
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(decl, "v66", false, clock.now()))
        assertNull(recorder.snapshotAt(t1))
        assertEquals(66L, recorder.currentSnapshot().seq)
    }

    @Test
    fun `declaration validation duplicates identity check and recorder repeat guard are counted`() {
        val recorder = StateRecorder(
            clock = clock,
            processIdentifierProvider = { "proc-1" },
            telemetryService = telemetry,
            errorHandler = errorHandler,
        ).also { it.subscribe(eventBus) }

        val badName = StateDeclaration("Bad_Name", 100)
        eventBus.emit(StateBusKeys.DECLARATION, badName)
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(badName, "x", false, clock.now()))

        val firstDecl = StateDeclaration("network", 100)
        val secondDecl = StateDeclaration("network", 50)
        eventBus.emit(StateBusKeys.DECLARATION, firstDecl)
        eventBus.emit(StateBusKeys.DECLARATION, secondDecl)
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(secondDecl, "wifi", false, clock.now()))

        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(firstDecl, "wifi", false, clock.now()))
        // Repeat reaching recorder directly with 0 drops triggers guard
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(firstDecl, "wifi", false, clock.now()))
        // Repeat with drops > 0 is expected and not counted as repeat
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(firstDecl, "wifi", false, clock.now(), droppedByInstrumentation = 3))

        assertEquals(2, telemetry.appliedLimits.count { it == (StateV2Constants.LIMIT_DECLARATION to AppliedLimitType.DROP) })
        assertEquals(
            2,
            telemetry.appliedLimits.count {
                it == (StateV2Constants.LIMIT_UNDECLARED_UPDATE to AppliedLimitType.DROP)
            },
        )
        assertEquals(1, telemetry.appliedLimits.count { it == (StateV2Constants.LIMIT_REPEAT to AppliedLimitType.DROP) })
        assertEquals(1L, recorder.currentSnapshot().seq)
    }

    @Test
    fun `opening a journal while another is open closes the previous and tracks an error`() {
        val recorder = StateRecorder(
            clock = clock,
            processIdentifierProvider = { "proc-1" },
            telemetryService = telemetry,
            errorHandler = errorHandler,
        ).also { it.subscribe(eventBus) }

        val firstSink = RecordingSink()
        val secondSink = RecordingSink()
        recorder.openJournal(firstSink, clock.now())
        recorder.openJournal(secondSink, clock.now())

        assertNotNull(firstSink.closed)
        assertNotNull(secondSink.opened)
        assertEquals(SdkErrorType.SessionPartEndMissed.toString(), errorHandler.sdkErrorMessages.single().msg)
    }

    @Test
    fun `event bus delivers every update from a state data source and ignores duplicate enable`() {
        val seenUpdates = mutableListOf<StateUpdate>()
        eventBus.addHandler(StateBusKeys.UPDATE) { seenUpdates.add(it) }

        val recorder = StateRecorder(
            clock = clock,
            processIdentifierProvider = { "proc-1" },
            telemetryService = telemetry,
            errorHandler = errorHandler,
        ).also { it.subscribe(eventBus) }

        val args = FakeInstrumentationArgs(
            clock = clock,
            errorHandler = errorHandler,
            configService = FakeConfigService(stateV2ActiveOverride = true),
            eventBus = eventBus,
            telemetryService = telemetry,
            processStartTimeMs = clock.now(),
        )
        val dataSource = TestStateDataSource(args)
        dataSource.onDataCaptureEnabled()
        // Calling onDataCaptureEnabled a second time is a no-op and emits no duplicate initial value
        dataSource.onDataCaptureEnabled()
        clock.tick(10L)
        dataSource.onStateChange("v1", clock.now())
        clock.tick(10L)
        dataSource.onStateChange("v2", clock.now())

        assertEquals(listOf("UNKNOWN", "v1", "v2"), seenUpdates.map { it.value })
        assertEquals("v2", recorder.currentSnapshot().findEntry("test")?.value)
    }

    @Test
    fun `stopped journal stops recording further changes without counting limits or not in session`() {
        val recorder = StateRecorder(
            clock = clock,
            processIdentifierProvider = { "proc-1" },
            telemetryService = telemetry,
            errorHandler = errorHandler,
        ).also { it.subscribe(eventBus) }

        val decl = StateDeclaration("network", 1)
        eventBus.emit(StateBusKeys.DECLARATION, decl)

        val failingSink = object : StateJournalSink {
            override var isStopped: Boolean = false
            override fun enqueueOpen(data: JournalOpenData): StateJournalRecordHandle? =
                StateJournalRecordHandle().apply { markWritten() }
            override fun enqueueChange(data: JournalChangeData): StateJournalRecordHandle? {
                isStopped = true
                return null
            }
            override fun enqueueLimit(data: JournalLimitData): StateJournalRecordHandle? = null
            override fun enqueueClose(data: JournalCloseData): StateJournalRecordHandle? = null
            override fun closeFile() {}
        }

        recorder.openJournal(failingSink, clock.now())
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(decl, "v1", false, clock.now()))
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(decl, "v2", false, clock.now()))
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(decl, "v3", false, clock.now()))

        val nextSink = RecordingSink()
        recorder.rotateJournal(nextSink, clock.now())

        assertEquals(
            1,
            telemetry.appliedLimits.count {
                it == (StateV2Constants.LIMIT_JOURNAL_STOPPED to AppliedLimitType.DROP)
            },
        )
        assertEquals(
            0,
            telemetry.appliedLimits.count {
                it == (StateV2Constants.LIMIT_STATE_CHANGE to AppliedLimitType.DROP)
            },
        )
        assertEquals(3L, nextSink.opened?.initialSeq)
        assertTrue(nextSink.opened?.notInSessionCounts.orEmpty().isEmpty())
    }

    @Test
    fun `rejected or failing background worker stops journal without throwing to callers`() {
        val pool = io.embrace.android.embracesdk.internal.injection.WorkerThreadPoolImpl(errorHandler)
        val sdkWorker = pool.backgroundWorker(io.embrace.android.embracesdk.internal.worker.Worker.Background.SessionPersistenceWorker)
        pool.close()

        val tempDir = java.nio.file.Files.createTempDirectory("state-recorder-shutdown").toFile()
        try {
            val partDir = io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory(
                clock.now(),
                "uuid-sd",
                "usid-sd",
                "part-sd",
            )
            java.io.File(tempDir, partDir.dirName).mkdirs()
            val target = io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget(
                lazy { tempDir },
                clock,
            ) { partDir }
            val journalWriter = io.embrace.android.embracesdk.internal.session.persistence.StateJournalWriter(
                target = target,
                worker = sdkWorker,
                errorHandler = errorHandler,
                telemetryService = telemetry,
            )
            val recorder = StateRecorder(
                clock = clock,
                processIdentifierProvider = { "proc-sd" },
                telemetryService = telemetry,
                errorHandler = errorHandler,
            ).also { it.subscribe(eventBus) }

            val decl = StateDeclaration("network", 100)
            eventBus.emit(StateBusKeys.DECLARATION, decl)
            recorder.openJournal(journalWriter, clock.now())
            eventBus.emit(StateBusKeys.UPDATE, StateUpdate(decl, "wifi", false, clock.now()))

            assertTrue(journalWriter.isStopped)
            assertEquals("wifi", recorder.currentSnapshot().findEntry("network")?.value)

            val throwingSink = object : StateJournalSink {
                override var isStopped: Boolean = false
                override fun enqueueOpen(data: JournalOpenData): StateJournalRecordHandle? {
                    isStopped = true
                    error("worker threw")
                }

                override fun enqueueChange(data: JournalChangeData): StateJournalRecordHandle? {
                    isStopped = true
                    error("worker threw")
                }

                override fun enqueueLimit(data: JournalLimitData): StateJournalRecordHandle? = null
                override fun enqueueClose(data: JournalCloseData): StateJournalRecordHandle? = null
                override fun closeFile() {}
            }
            recorder.rotateJournal(throwingSink, clock.now())
            eventBus.emit(StateBusKeys.UPDATE, StateUpdate(decl, "none", false, clock.now()))
            assertTrue(throwingSink.isStopped)
            assertEquals("none", recorder.currentSnapshot().findEntry("network")?.value)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `providers run before recorderLock is taken, opening preserves snapshot order, and throws clear counts`() {
        val declZeta = StateDeclaration("zeta", 100)
        val declAlpha = StateDeclaration("alpha", 100)
        val declMiddle = StateDeclaration("middle", 100)
        var recorderRef: StateRecorder? = null
        var throwOnNextProviderCall = false
        val recorder = StateRecorder(
            clock = clock,
            processIdentifierProvider = {
                if (throwOnNextProviderCall) {
                    throwOnNextProviderCall = false
                    error("provider boom")
                }
                // If recorderLock were held here, running an update on another thread would deadlock
                val latch = java.util.concurrent.CountDownLatch(1)
                val t = Thread {
                    recorderRef?.onUpdate(StateUpdate(declZeta, "z2", false, clock.now()))
                    latch.countDown()
                }
                t.start()
                assertTrue("Provider must be invoked outside recorderLock", latch.await(2, java.util.concurrent.TimeUnit.SECONDS))
                "proc-unlocked"
            },
            telemetryService = telemetry,
            errorHandler = errorHandler,
        ).also {
            recorderRef = it
            it.subscribe(eventBus)
        }

        eventBus.emit(StateBusKeys.DECLARATION, declZeta)
        eventBus.emit(StateBusKeys.DECLARATION, declAlpha)
        eventBus.emit(StateBusKeys.DECLARATION, declMiddle)

        // First values reported out of alphabetical order: zeta -> alpha -> middle
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(declZeta, "z1", false, clock.now()))
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(declAlpha, "a1", false, clock.now()))
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(declMiddle, "m1", false, clock.now()))

        // 1. Failed enqueueOpen discards earlier not-in-session counts
        val failingOpenSink = object : StateJournalSink {
            override val isStopped: Boolean = false
            override fun enqueueOpen(data: JournalOpenData): StateJournalRecordHandle? = null
            override fun enqueueChange(data: JournalChangeData): StateJournalRecordHandle? = null
            override fun enqueueLimit(data: JournalLimitData): StateJournalRecordHandle? = null
            override fun enqueueClose(data: JournalCloseData): StateJournalRecordHandle? = null
            override fun closeFile() {}
        }
        recorder.openJournal(failingOpenSink, clock.now())
        recorder.closeJournal()

        // 2. Provider throw during openJournal clears not-in-session counts and keeps stopped sink active for that part
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(declAlpha, "a2", false, clock.now()))
        throwOnNextProviderCall = true
        val thrownPartSink = RecordingSink()
        val threw = runCatching { recorder.openJournal(thrownPartSink, clock.now()) }.isFailure
        assertTrue(threw)
        // Changes during the journal-less part do not accumulate not-in-session counts
        eventBus.emit(StateBusKeys.UPDATE, StateUpdate(declAlpha, "a3", false, clock.now()))
        recorder.closeJournal()

        // 3. Next journal opens with empty not-in-session counts and initialValues matching live snapshot order
        val goodSink = RecordingSink()
        recorder.openJournal(goodSink, clock.now())
        assertTrue(goodSink.opened?.notInSessionCounts.orEmpty().isEmpty())
        assertEquals("proc-unlocked", goodSink.opened?.processIdentifier)
        val expectedOrder = listOf("zeta", "alpha", "middle")
        assertEquals(expectedOrder, recorder.currentSnapshot().entries.map { it.name })
        assertEquals(expectedOrder, goodSink.opened?.initialValues?.map { it.name })
    }

    @Test
    fun `update throwing in clock leaves state untouched and throwing in replay keeps change and counts event drop`() {
        var throwClock = false
        val flakeyClock = io.embrace.android.embracesdk.internal.clock.Clock {
            if (throwClock) {
                throwClock = false
                error("clock boom")
            }
            clock.now()
        }
        var throwReplayChange = false
        var throwReplaySnapshot = false
        val flakeyReplay = object : StateReplaySink {
            val changes = mutableListOf<JournalChangeData>()
            override fun enqueueSnapshot(
                partStartTimeMs: Long,
                snapshot: StateSnapshot,
                journalHandle: StateJournalRecordHandle,
            ) {
                if (throwReplaySnapshot) {
                    throwReplaySnapshot = false
                    error("snapshot replay boom")
                }
            }

            override fun enqueueChange(
                change: JournalChangeData,
                snapshot: StateSnapshot,
                previousEntry: StateEntry?,
                journalHandle: StateJournalRecordHandle,
            ): Boolean {
                if (throwReplayChange) {
                    throwReplayChange = false
                    error("change replay boom")
                }
                changes.add(change)
                return true
            }
        }
        val err = FakeErrorHandler(throwOnSdkError = false)
        val tel = FakeInternalTelemetryService()
        val bus = EventBus(err)
        val recorder = StateRecorder(
            clock = flakeyClock,
            processIdentifierProvider = { "proc-throw" },
            telemetryService = tel,
            errorHandler = err,
            replaySinkProvider = { flakeyReplay },
        ).also { it.subscribe(bus) }

        val sink = RecordingSink()
        recorder.openJournal(sink, clock.now())

        val args = FakeInstrumentationArgs(
            clock = clock,
            errorHandler = err,
            configService = FakeConfigService(stateV2ActiveOverride = true),
            eventBus = bus,
            telemetryService = tel,
            processStartTimeMs = clock.now(),
        )
        val dataSource = TestStateDataSource(args)
        dataSource.onDataCaptureEnabled()
        assertEquals(1L, recorder.currentSnapshot().seq)

        // 1. Clock throws during update with drops: bus catches, no seq spent, no drop counted, value stays UNKNOWN
        clock.tick(10L)
        throwClock = true
        dataSource.onStateChange("lost-v2", clock.now(), droppedTransitions = 3)
        assertEquals(1, err.sdkErrorMessages.size)
        assertEquals(1L, recorder.currentSnapshot().seq)
        assertEquals("UNKNOWN", recorder.currentSnapshot().findEntry("test")?.value)
        assertEquals(1, sink.changes.size)

        // Data source holds "lost-v2" while recorder holds "UNKNOWN"; repeat-with-drops from data source records "lost-v2" as seq 2
        clock.tick(10L)
        dataSource.onStateChange("lost-v2", clock.now(), droppedTransitions = 2)
        assertEquals(2L, recorder.currentSnapshot().seq)
        assertEquals("lost-v2", recorder.currentSnapshot().findEntry("test")?.value)
        assertEquals(listOf(1L, 2L), sink.changes.map { it.seq })

        // Repeat the throw case and recover via the old value: guard counts state_repeat and spends no seq
        clock.tick(10L)
        throwClock = true
        dataSource.onStateChange("lost-v3", clock.now())
        assertEquals(2L, recorder.currentSnapshot().seq)
        clock.tick(10L)
        dataSource.onStateChange("lost-v2", clock.now())
        assertEquals(2L, recorder.currentSnapshot().seq)
        assertEquals(
            1,
            tel.appliedLimits.count { it == (StateV2Constants.LIMIT_REPEAT to AppliedLimitType.DROP) },
        )

        // Verify only the 2 drops from the recorded update appear on close (the 3 from the thrown update were not counted)
        recorder.closeJournal()
        val testSummary = sink.closed?.stateSummaries?.single { it.name == "test" }
        assertEquals(2, testSummary?.reportedDropCount)

        // 2. Replay throws on enqueueChange (fresh bus so handler error tracking is strictly asserted)
        val err2 = FakeErrorHandler(throwOnSdkError = false)
        val tel2 = FakeInternalTelemetryService()
        val bus2 = EventBus(err2)
        val recorder2 = StateRecorder(
            clock = clock,
            processIdentifierProvider = { "proc-replay-throw" },
            telemetryService = tel2,
            errorHandler = err2,
            replaySinkProvider = { flakeyReplay },
        ).also { it.subscribe(bus2) }
        val sink2 = RecordingSink()
        recorder2.openJournal(sink2, clock.now())
        val args2 = FakeInstrumentationArgs(
            clock = clock,
            errorHandler = err2,
            configService = FakeConfigService(stateV2ActiveOverride = true),
            eventBus = bus2,
            telemetryService = tel2,
            processStartTimeMs = clock.now(),
        )
        val dataSource2 = TestStateDataSource(args2)
        dataSource2.onDataCaptureEnabled()
        assertEquals(1L, recorder2.currentSnapshot().seq)

        // Throwing attributes map is materialized before sequence or drops change, leaving state untouched
        val throwingMap = object : AbstractMap<String, String>() {
            override val entries: Set<Map.Entry<String, String>>
                get() = error("bad attributes map")
        }
        val declTest = StateDeclaration("attr-throw", 100, listOf("k"))
        bus2.emit(StateBusKeys.DECLARATION, declTest)
        bus2.emit(StateBusKeys.UPDATE, StateUpdate(declTest, "bad", false, clock.now(), throwingMap, droppedByInstrumentation = 5))
        assertEquals(1L, recorder2.currentSnapshot().seq)
        assertNull(recorder2.currentSnapshot().findEntry("attr-throw"))

        clock.tick(10L)
        throwReplayChange = true
        dataSource2.onStateChange("replay-threw", clock.now())
        assertEquals(1, err2.sdkErrorMessages.size)
        assertEquals(2L, recorder2.currentSnapshot().seq)
        assertEquals("replay-threw", recorder2.currentSnapshot().findEntry("test")?.value)
        assertEquals(2L, sink2.changes.last().seq)
        assertEquals(
            1,
            tel2.appliedLimits.count { it == (StateV2Constants.LIMIT_CHANGE_EVENT to AppliedLimitType.DROP) },
        )

        // Journal was not stopped; subsequent change still records and replays
        clock.tick(10L)
        dataSource2.onStateChange("after-replay-throw", clock.now())
        assertEquals(3L, recorder2.currentSnapshot().seq)
        assertEquals(3L, sink2.changes.last().seq)
        assertEquals("after-replay-throw", flakeyReplay.changes.last().newValue)

        // 3. Replay throws on enqueueSnapshot: openJournal and rotateJournal still report oldStopCount and SessionPartEndMissed via finally
        val eventsBeforeSnapshotThrow = tel2.appliedLimits.count {
            it == (StateV2Constants.LIMIT_CHANGE_EVENT to AppliedLimitType.DROP)
        }
        val failingCloseSink = object : StateJournalSink {
            override val isStopped: Boolean = false
            override fun enqueueOpen(data: JournalOpenData): StateJournalRecordHandle =
                StateJournalRecordHandle().apply { markWritten() }
            override fun enqueueChange(data: JournalChangeData): StateJournalRecordHandle =
                StateJournalRecordHandle().apply { markWritten() }
            override fun enqueueLimit(data: JournalLimitData): StateJournalRecordHandle =
                StateJournalRecordHandle().apply { markWritten() }
            override fun enqueueClose(data: JournalCloseData): StateJournalRecordHandle? = null
            override fun closeFile() {}
        }
        recorder2.closeJournal()
        recorder2.openJournal(failingCloseSink, clock.now())

        throwReplaySnapshot = true
        val nextSink = RecordingSink()
        val openErr = runCatching { recorder2.openJournal(nextSink, clock.now()) }.exceptionOrNull()
        assertEquals("snapshot replay boom", openErr?.message)
        assertNotNull(nextSink.opened)
        assertEquals(
            1,
            err2.sdkErrorMessages.count { it.msg == SdkErrorType.SessionPartEndMissed.toString() },
        )
        assertEquals(
            1,
            tel2.appliedLimits.count { it == (StateV2Constants.LIMIT_JOURNAL_STOPPED to AppliedLimitType.DROP) },
        )
        assertEquals(
            eventsBeforeSnapshotThrow,
            tel2.appliedLimits.count { it == (StateV2Constants.LIMIT_CHANGE_EVENT to AppliedLimitType.DROP) },
        )

        recorder2.closeJournal()
        recorder2.openJournal(failingCloseSink, clock.now())
        throwReplaySnapshot = true
        val rotatedSink = RecordingSink()
        val rotateErr = runCatching { recorder2.rotateJournal(rotatedSink, clock.now()) }.exceptionOrNull()
        assertEquals("snapshot replay boom", rotateErr?.message)
        assertNotNull(rotatedSink.opened)
        assertEquals(
            2,
            tel2.appliedLimits.count { it == (StateV2Constants.LIMIT_JOURNAL_STOPPED to AppliedLimitType.DROP) },
        )
        assertEquals(
            eventsBeforeSnapshotThrow,
            tel2.appliedLimits.count { it == (StateV2Constants.LIMIT_CHANGE_EVENT to AppliedLimitType.DROP) },
        )
    }

    private class RecordingSink : StateJournalSink {
        override val isStopped: Boolean = false
        var opened: JournalOpenData? = null
        var closed: JournalCloseData? = null
        val changes = mutableListOf<JournalChangeData>()
        val limits = mutableListOf<JournalLimitData>()

        override fun enqueueOpen(data: JournalOpenData): StateJournalRecordHandle {
            opened = data
            return StateJournalRecordHandle().apply { markWritten() }
        }

        override fun enqueueChange(data: JournalChangeData): StateJournalRecordHandle {
            changes.add(data)
            return StateJournalRecordHandle().apply { markWritten() }
        }

        override fun enqueueLimit(data: JournalLimitData): StateJournalRecordHandle {
            limits.add(data)
            return StateJournalRecordHandle().apply { markWritten() }
        }

        override fun enqueueClose(data: JournalCloseData): StateJournalRecordHandle {
            closed = data
            return StateJournalRecordHandle().apply { markWritten() }
        }

        override fun closeFile() {}
    }
}
