package io.embrace.android.embracesdk.testcases.features.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.session.persistence.FileStateJournalStorage
import io.embrace.android.embracesdk.internal.session.persistence.ReadStateJournal
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testcases.features.createNativeSymbolsForCurrentArch
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePreSdkStartInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.actions.StoredNativeCrashData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What the next launch delivers for a session part whose process died, from the files that process left.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateRecorderDeadPartTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = recorderTestRule()

    @Test
    fun `relaunch after a kill builds emb-states from the complete journal records and flags it truncated`() {
        firstLaunch {
            checkNotNull(embrace.startSpan("started-too-long-ago-to-place", startTimeMs = clock.now() - LONG_AGO_MS))
            assertTrue(checkNotNull(embrace.startSpan("ended-before-a")).stop())
            checkNotNull(embrace.startSpan("started-before-a"))
            setTestState("a")
            checkNotNull(embrace.startSpan("started-after-a"))
            setTestState("b")
            persistDueWrites()
            holdWrites()
            setTestState("never-written")
        }

        // the kill landed while the last record was being written: the file ends part way through it
        val journal = journalFile(partDirsOnDisk().single())
        RandomAccessFile(journal, "rw").use { it.setLength(journal.length() - 3) }

        relaunch {
            val part = getSessionEnvelopes(1).single()
            val changeLog = part.changeLog()
            assertEquals(Span.Status.ERROR, changeLog.status)
            assertEquals("failure", changeLog.attr("emb.error_code"))
            assertEquals("true", changeLog.attr("emb.app.state.truncated"))
            assertEquals(listOf("a"), changeLog.eventsOf("test").map { it["emb.app.state.new_value"] })
            assertEquals("UNKNOWN", changeLog.attr("emb.app.state.initial_value.test"))
            assertTrue(checkNotNull(changeLog.attr("emb.app.state.not_in_session_count.test")).toInt() > 0)
            val closingKeys = changeLog.attributes.orEmpty().mapNotNull { it.key }.filter {
                it.contains("dropped_") || it.contains("final_") || it.contains("change_limit")
            }
            assertTrue(closingKeys.isEmpty())

            // what was written is an unbroken run from where the part opened
            val opened = checkNotNull(changeLog.attr("emb.app.state.initial_seq")).toLong()
            val sequences = changeLog.eventSequences()
            assertEquals((opened + 1..opened + sequences.size).toList(), sequences)
            assertEquals(part.findSessionPartSpan().startTimeNanos, changeLog.startTimeNanos)
            assertEquals(part.findSessionPartSpan().endTimeNanos, changeLog.endTimeNanos)
            assertSame(changeLog, part.data.spans?.last())

            // open spans get end_seq = the journal's top sequence; one that already started at that sequence gets none
            val highest = sequences.last().toString()
            val before = part.findSpansByName("started-before-a").single()
            assertEquals(Span.Status.ERROR, before.status)
            assertEquals((sequences.last() - 1).toString(), before.attr("emb.app.state.seq"))
            assertEquals(highest, before.attr("emb.app.state.end_seq"))
            val after = part.findSpansByName("started-after-a").single()
            assertEquals(highest, after.attr("emb.app.state.seq"))
            assertNull(after.attr("emb.app.state.end_seq"))
            assertEquals(highest, part.findSessionPartSpan().attr("emb.app.state.end_seq"))

            // a span with no seq attribute still gets end_seq, and a completed span's attributes are untouched
            val unplaced = part.findSpansByName("started-too-long-ago-to-place").single()
            assertNull(unplaced.attr("emb.app.state.seq"))
            assertEquals(highest, unplaced.attr("emb.app.state.end_seq"))
            val ended = part.findSpansByName("ended-before-a").single()
            assertEquals(before.attr("emb.app.state.seq"), ended.attr("emb.app.state.seq"))
            assertNull(ended.attr("emb.app.state.end_seq"))
            assertEquals(Span.Status.UNSET, ended.status)
            assertTrue(partDirsOnDisk().none { it.name.endsWith(checkNotNull(part.findSessionPartSpan().attr("emb.session_part_id"))) })
        }
    }

    @Test
    fun `relaunch after a kill still reports the change limit that was hit`() {
        firstLaunch {
            repeat(105) { setTestState("v$it") }
            persistDueWrites()
        }
        relaunch {
            val changeLog = getSessionEnvelopes(1).single().changeLog()
            assertEquals("true", changeLog.attr("emb.app.state.truncated"))
            assertEquals("100", changeLog.attr("emb.app.state.change_limit.test"))
            assertEquals(100, changeLog.eventsOf("test").size)
            assertNull(changeLog.attr("emb.app.state.dropped_count.test"))
            assertNull(changeLog.attr("emb.app.state.final_value.test"))
            assertNull(changeLog.attr("emb.app.state.global_change_limit"))
        }
    }

    @Test
    fun `native crash log takes its state attributes from the crashed process's journal`() {
        lateinit var deadPart: SessionIdsSnapshot
        var crashTimeMs = 0L
        val logExporter = FakeLogRecordExporter()
        firstLaunch(instrumentedConfig = nativeCrashConfig) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            repeat(103) { setTestState("dead-$it") }
            persistDueWrites()
            crashTimeMs = clock.now()
        }
        relaunchWithNativeCrash(deadPart, crashTimeMs, logExporter) {
            val changeLog = getSessionEnvelopes(1).single().changeLog()
            val logs = getLogEnvelopes(2, logsOrderedByTimestamp = false)
            val crashLog = logs.flatMap { it.data.logs.orEmpty() }.single { it.attr("emb.type") == EmbType.System.NativeCrash.value }

            // expected stamp: replay emb-states up to its final event
            val listedLast = changeLog.eventSequences().last()
            assertEquals(changeLog.valuesAt(listedLast), crashLog.stateValues())
            assertEquals("dead-99", crashLog.stateValues()["test"])
            assertEquals((listedLast + 1).toString(), crashLog.attr("emb.app.state.seq"))

            // the state that had reached its limit is the only one marked as possibly not at its last value
            val marks = crashLog.attributes.orEmpty().filter { checkNotNull(it.key).startsWith("emb.app.state.stale.") }
            assertEquals(listOf("emb.app.state.stale.test" to "true"), marks.map { it.key to it.data })
            // the timestamp is the crash's. The emit time is present and is another moment: this launch's clock, which in this
            // harness restarts below the first launch's
            assertEquals(crashTimeMs * 1_000_000, crashLog.timeUnixNano)
            val observed = checkNotNull(crashLog.attr("emb.observed_time_unix_nano")).toLong()
            assertNotEquals(crashLog.timeUnixNano, observed)

            // the app's exporter gets the same stamp in its plain form, and when the SDK saw the log in the observed time field
            val exported = logExporter.exportedLogs.single { it.attributes["emb.type"] == EmbType.System.NativeCrash.value }
            assertEquals("dead-99", exported.attributes["emb.app.state.value.test"])
            assertEquals(listedLast + 1, exported.attributes["emb.app.state.seq"])
            assertEquals(true, exported.attributes["emb.app.state.stale.test"])
            assertNull(exported.attributes["emb.app.state.packed"])

            // on the record the flag is written ahead of every value, after the number
            val stateKeys = exported.attributes.keys.filter { it.startsWith(STATE_STEM) }
            assertEquals(listOf("emb.app.state.seq", "emb.app.state.stale.test"), stateKeys.take(2))
            assertTrue(stateKeys.drop(2).all { it.startsWith("emb.app.state.value") })
            assertEquals(crashLog.attr("emb.observed_time_unix_nano"), exported.observedTimestamp.toString())
            assertNotEquals(exported.timestamp, exported.observedTimestamp)

            // a log of the relaunched process has its own values and no stale flag
            val own = logs.flatMap { it.data.logs.orEmpty() }.single { it.body == "from-the-new-process" }
            assertEquals("UNKNOWN", own.stateValues()["test"])
            assertNull(own.attr("emb.app.state.stale.test"))
            assertTrue(own.stateSequence() < listedLast)
        }
    }

    @Test
    fun `an Open record with an empty snapshot yields a native crash log without state keys and no end_seq on open spans`() {
        lateinit var deadPart: SessionIdsSnapshot
        var crashTimeMs = 0L
        val logExporter = FakeLogRecordExporter()
        firstLaunch(instrumentedConfig = nativeCrashConfig) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            checkNotNull(embrace.startSpan("started-too-long-ago-to-place", startTimeMs = clock.now() - LONG_AGO_MS))
            checkNotNull(embrace.startSpan("left-running"))
            setTestState("a")
            persistDueWrites()
            crashTimeMs = clock.now()
        }

        // a journal holding nothing but an Open record with an empty snapshot
        val journal = journalFile(partDirsOnDisk().single())
        assertTrue(journal.delete())
        StateJournalWriter(FileStateJournalStorage(journal)).apply {
            assertTrue(append(StateJournalRecord.Open(crashTimeMs, StateSnapshot.EMPTY, emptyList())))
            close()
        }

        relaunchWithNativeCrash(deadPart, crashTimeMs, logExporter) {
            // the part is delivered with a change log that lists nothing
            val part = getSessionEnvelopes(1).single()
            assertTrue(part.changeLog().events.isNullOrEmpty())
            assertEquals("0", part.changeLog().attr("emb.app.state.initial_seq"))

            // the journal's highest sequence is 0, so neither span gets end_seq
            assertNull(part.findSpansByName("left-running").single().attr("emb.app.state.end_seq"))
            assertNull(part.findSessionPartSpan().attr("emb.app.state.end_seq"))
            val unplaced = part.findSpansByName("started-too-long-ago-to-place").single()
            assertNull(unplaced.attr("emb.app.state.seq"))
            assertNull(unplaced.attr("emb.app.state.end_seq"))

            // and the crash's log says nothing of state, in either form, while this process's own log is stamped as usual
            val logs = getLogEnvelopes(2, logsOrderedByTimestamp = false).flatMap { it.data.logs.orEmpty() }
            val crashLog = logs.single { it.attr("emb.type") == EmbType.System.NativeCrash.value }
            assertTrue(crashLog.attributes.orEmpty().none { checkNotNull(it.key).startsWith(STATE_STEM) })
            val exported = logExporter.exportedLogs.single { it.attributes["emb.type"] == EmbType.System.NativeCrash.value }
            assertTrue(exported.attributes.keys.none { it.startsWith(STATE_STEM) })
            assertEquals("UNKNOWN", logs.single { it.body == "from-the-new-process" }.stateValues()["test"])
        }
    }

    @Test
    fun `relaunch after a kill with the span snapshots file gone sends the native crash log with the journal's values and no session`() {
        lateinit var deadPart: SessionIdsSnapshot
        var crashTimeMs = 0L
        val logExporter = FakeLogRecordExporter()
        firstLaunch(instrumentedConfig = nativeCrashConfig) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            setTestState("dead-value")
            persistDueWrites()
            crashTimeMs = clock.now()
        }

        // the session part span was still running, so it is in the snapshots file. Without that file only the directory names the part
        val partDir = partDirsOnDisk().single()
        assertTrue(File(partDir, "span_snapshots.pb").delete())

        relaunchWithNativeCrash(deadPart, crashTimeMs, logExporter) {
            val logs = getLogEnvelopes(2, logsOrderedByTimestamp = false).flatMap { it.data.logs.orEmpty() }
            val crashLog = logs.single { it.attr("emb.type") == EmbType.System.NativeCrash.value }
            assertEquals("dead-value", crashLog.stateValues()["test"])

            // only the session part span names the crashed process. emb.state is what a crash with no part on disk is given
            assertNull(crashLog.attr("emb.process_identifier"))
            assertEquals("background", crashLog.attr("emb.state"))

            // the crash is sent before the part's directory is removed, so by now the part has been dealt with
            assertEquals(0, getSessionEnvelopes(0).size)
            assertTrue(partDirsOnDisk().none { it.name == partDir.name })
            val exported = logExporter.exportedLogs.single { it.attributes["emb.type"] == EmbType.System.NativeCrash.value }
            assertEquals("dead-value", exported.attributes["emb.app.state.value.test"])
            assertEquals(crashLog.stateSequence(), exported.attributes["emb.app.state.seq"])

            // a log of the relaunched process has its own values
            assertEquals("UNKNOWN", logs.single { it.body == "from-the-new-process" }.stateValues()["test"])
        }
    }

    @Test
    fun `relaunch after a JVM crash delivers emb-states without the truncated flag`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            setupAction = { getFakeErrorHandler().throwOnSdkError = false },
            testCaseAction = {
                recordSession(endInBackground = false) {
                    repeat(102) { setTestState("v$it") }
                    simulateJvmUncaughtException(RuntimeException("Boom!"))
                }
            },
            assertAction = {
                // journal file after the JVM crash handler ran: closed, not stopped
                val journal = journalOnDisk(partDirsOnDisk().single()) as ReadStateJournal.Contents
                assertTrue(journal.closed)
            },
        )
        relaunch {
            val changeLog = getSessionEnvelopes(1).single().changeLog()
            assertNull(changeLog.attr("emb.app.state.truncated"))
            assertEquals(Span.Status.UNSET, changeLog.status)
            assertEquals(100, changeLog.eventsOf("test").size)
            assertEquals("2", changeLog.attr("emb.app.state.dropped_count.test"))
            assertEquals("v101", changeLog.attr("emb.app.state.final_value.test"))
        }
    }

    @Test
    fun `an unsupported journal version yields no emb-states span and one state_journal_unread count`() {
        firstLaunch {
            checkNotNull(embrace.startSpan("left-running"))
            setTestState("a")
            persistDueWrites()
        }

        // written by a version of the journal this SDK does not read
        val journal = journalFile(partDirsOnDisk().single())
        RandomAccessFile(journal, "rw").use {
            it.seek(1)
            it.write(9)
        }

        relaunch(testCaseAction = { recordSession() }) {
            val parts = getSessionEnvelopes(2, assertOrdering = false)
            val dead = parts.single { it.findSpansByName("left-running").isNotEmpty() }
            val own = parts.single { it !== dead }
            assertNull(dead.changeLogOrNull())
            assertNull(dead.findSpansByName("left-running").single().attr("emb.app.state.end_seq"))
            assertNull(dead.findSessionPartSpan().attr("emb.app.state.end_seq"))

            // the count is on the relaunch's own payload, exactly once, and not on the old part's
            assertEquals("1", own.limitCount("state_journal_unread"))
            assertNull(dead.limitCount("state_journal_unread"))
            assertEquals("true", own.changeLog().attr("emb.private"))
        }
    }

    @Test
    fun `relaunching with the recorder off delivers the old part without an emb-states span`() {
        firstLaunch {
            setTestState("a")
            checkNotNull(embrace.startSpan("left-running"))
            persistDueWrites()
        }

        // the journal is ignored and deleted along with the directory; what the old process wrote on its spans is untouched
        relaunch(remoteConfig = RemoteConfig(pctMultiFilePersistenceEnabled = 100.0f)) {
            val part = getSessionEnvelopes(1).single()
            assertNull(part.changeLogOrNull())
            val leftRunning = part.findSpansByName("left-running").single()
            assertTrue(checkNotNull(leftRunning.attr("emb.app.state.seq")).toLong() > 0)
            assertNull(leftRunning.attr("emb.app.state.end_seq"))
            assertTrue(part.findSpansOfType(EmbType.State).isEmpty())
            assertTrue(partDirsOnDisk().none { journalFile(it).exists() })
        }
    }

    @Test
    fun `relaunching with the recorder on delivers a part that has no journal unchanged`() {
        firstLaunch(remoteConfig = RemoteConfig(pctMultiFilePersistenceEnabled = 100.0f)) {
            setTestState("a")
            persistDueWrites()
        }
        assertFalse(journalFile(partDirsOnDisk().single()).exists())
        relaunch {
            val part = getSessionEnvelopes(1).single()
            assertNull(part.changeLogOrNull())
            assertTrue(part.findSpansOfType(EmbType.State).any { it.name == "emb-state-test" })
            assertTrue(part.data.spans.orEmpty().none { span -> span.attributes.orEmpty().any { it.key?.startsWith(STATE_STEM) == true } })
        }
    }

    @Test
    fun `a change event still queued at process death is never emitted after relaunch`() {
        val seen = CopyOnWriteArrayList<Any?>()
        val processor = FakeLogRecordProcessor { record ->
            if (record.eventName == "emb.app.state.change") {
                seen.add(record.attributes["emb.app.state.new_value"])
            }
        }
        firstLaunch(preSdkStartAction = { embrace.addLogRecordProcessor(processor) }) {
            setTestState("handed-over")
            testRule.setup.getFakedWorkerExecutor(Worker.Background.StateEventWorker).blockingMode = true
            setTestState("written-and-never-handed-over")
            persistDueWrites()
        }
        assertTrue("handed-over" in seen)
        assertFalse("written-and-never-handed-over" in seen)

        relaunch(preSdkStartAction = { embrace.addLogRecordProcessor(processor) }) {
            // the change is in the journal and in what Embrace gets, and the app's receivers never hear of it
            val changeLog = getSessionEnvelopes(1).single().changeLog()
            assertTrue(changeLog.eventsOf("test").any { it["emb.app.state.new_value"] == "written-and-never-handed-over" })
            assertFalse("written-and-never-handed-over" in seen)
        }
    }

    @Test
    fun `relaunch payloads have no trace of a state set after the final part ended`() {
        var countAtFirstLaunch: String? = null
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession { setTestState("in-the-part") }
                setTestState("after-the-last-part")
                killProcess()
            },
            assertAction = {
                countAtFirstLaunch = getSessionEnvelopes(1).single().changeLog().attr(NOT_IN_SESSION_COUNT_OF_TEST)
            },
        )

        // no file of a session part holds the value for a later launch to find
        val partFiles = partDirsOnDisk().flatMap { dir -> dir.walk().filter(File::isFile).toList() }
        assertTrue(partFiles.none { String(it.readBytes(), Charsets.ISO_8859_1).contains("after-the-last-part") })

        relaunch(testCaseAction = { recordSession() }) {
            val own = getSessionEnvelopes(1).single().changeLog()
            val everything = own.attributes.orEmpty() + own.events.orEmpty().flatMap { it.attributes.orEmpty() }
            assertTrue(everything.none { it.data == "after-the-last-part" })

            // this launch's first part opens with the same tally for the state as the first launch's did, so the tally holds
            // this process's own updates and nothing carried over from the one before
            assertEquals(countAtFirstLaunch, own.attr(NOT_IN_SESSION_COUNT_OF_TEST))
            assertEquals("UNKNOWN", own.attr("emb.app.state.initial_value.test"))
        }
    }

    /**
     * Runs a launch whose process is killed some time after [action] ran in a foreground part that was still in progress.
     */
    private fun firstLaunch(
        remoteConfig: RemoteConfig = RECORDER_ON,
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        preSdkStartAction: EmbracePreSdkStartInterface.() -> Unit = {},
        action: EmbraceActionInterface.() -> Unit,
    ) {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = remoteConfig,
            preSdkStartAction = preSdkStartAction,
            testCaseAction = {
                recordSession(endInBackground = false) { action() }
                killProcess()
            },
            assertAction = { assertEquals(0, getSessionEnvelopes(0).size) },
        )
    }

    /**
     * Starts the next process and runs [assertAction] against what it delivers.
     */
    private fun relaunch(
        remoteConfig: RemoteConfig = RECORDER_ON,
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        setupAction: EmbraceSetupInterface.() -> Unit = {},
        preSdkStartAction: EmbracePreSdkStartInterface.() -> Unit = {},
        testCaseAction: EmbraceActionInterface.() -> Unit = {},
        assertAction: EmbracePayloadAssertionInterface.() -> Unit,
    ) {
        testRule.services.networkConnectivityService.close()
        testRule.services.otelSdkConfig.close()
        testRule.services.workerThreadPool.close()

        // the earlier launch cached the config it ran under, which would otherwise win over the one persisted for this launch
        val context = ApplicationProvider.getApplicationContext<Context>()
        File(testSdkStorage(context).dir(SdkDir.REMOTE_CONFIG).toFile(), "cached_config").delete()
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = remoteConfig,
            setupAction = setupAction,
            preSdkStartAction = preSdkStartAction,
            testCaseAction = testCaseAction,
            assertAction = assertAction,
        )
    }

    /**
     * Starts the next process with the native crash of [deadPart] waiting to be sent, has it make one log of its own, and
     * runs [assertAction] against what it delivers.
     */
    private fun relaunchWithNativeCrash(
        deadPart: SessionIdsSnapshot,
        crashTimeMs: Long,
        logExporter: FakeLogRecordExporter,
        assertAction: EmbracePayloadAssertionInterface.() -> Unit,
    ) {
        val crash = NativeCrashData(
            nativeCrashId = "dead-process-crash",
            sessionPartId = deadPart.sessionPartId,
            userSessionId = deadPart.userSessionId,
            timestamp = crashTimeMs,
            crash = "crash",
            symbols = null,
        )
        relaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = { setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now())) },
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                embrace.logInfo("from-the-new-process")
                clock.tick(LOG_BATCH_WAIT_MS)
            },
            assertAction = assertAction,
        )
    }

    private fun EmbraceActionInterface.setTestState(value: String) {
        clock.tick(1)
        findDataSource<TestStateDataSource>().onStateChange(value, clock.now())
    }

    /**
     * Lets the delayed writes of spans still running come due and runs them.
     */
    private fun EmbraceActionInterface.persistDueWrites() {
        clock.tick(WRITE_DELAY_MS)
        testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).runCurrentlyBlocked()
    }

    private fun holdWrites() {
        testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = true
    }

    /**
     * Kills the process: whatever the worker that writes had not written dies with it.
     */
    private fun killProcess() {
        testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).apply {
            blockingMode = true
            shutdownNow()
        }
        testRule.services.intakeService.shutdown()
    }

    private fun storedNativeCrash(crash: NativeCrashData, nowMs: Long) = StoredNativeCrashData(
        sessionMetadata = null,
        crashMetadata = StoredTelemetryMetadata(
            timestamp = nowMs,
            uuid = "EB96C6A8AF09449A8547C7703CE6BDAE",
            processIdentifier = "8115ec91-3e5e-4d8a-816d-cc40306f9822",
            envelopeType = SupportedEnvelopeType.CRASH,
            complete = false,
            payloadType = PayloadType.NATIVE_CRASH,
        ),
        cachedCrashEnvelopeMetadata = null,
        nativeCrash = crash,
        partEnvelope = null,
        cachedCrashEnvelope = null,
    )

    private companion object {
        const val WRITE_DELAY_MS = 2_100L
        const val LOG_BATCH_WAIT_MS = 5_000L
        const val LONG_AGO_MS = 60_000L

        val nativeCrashConfig = FakeInstrumentedConfig(
            enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
            symbols = createNativeSymbolsForCurrentArch(mapOf("libfoo.so" to "symbol_content")),
        )
    }
}

private const val NOT_IN_SESSION_COUNT_OF_TEST = "emb.app.state.not_in_session_count.test"
