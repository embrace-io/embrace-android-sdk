package io.embrace.android.embracesdk.testcases.state

import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.WideLimitStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.behavior.DEFAULT_PERIODIC_CACHE_INTERVAL_MS
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.PersistedConfig
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testcases.features.createNativeSymbolsForCurrentArch
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePreSdkStartInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.actions.StoredNativeCrashData
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.findChangeLog
import io.embrace.android.embracesdk.testframework.assertions.findChangeLogOrNull
import io.embrace.android.embracesdk.testframework.assertions.listedSequences
import io.embrace.android.embracesdk.testframework.assertions.listedValuesOf
import io.embrace.android.embracesdk.testframework.assertions.packedValues
import io.embrace.android.embracesdk.testframework.assertions.stateRecorderRemoteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * What the launch after a process died delivers of the state the dead process had recorded.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateDeadPartTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(
            workersToFake = listOf(
                Worker.Background.SessionPersistenceWorker,
                Worker.Background.PeriodicCacheWorker,
                Worker.Background.NonIoRegWorker,
                Worker.Background.IoRegWorker,
                Worker.Background.StateReplayWorker,
            ),
        ).apply {
            getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.IoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = false
        }
    }

    @Test
    fun `resurrected part gets a truncated state span and end sequence numbers on open spans`() {
        killActiveSessionPart {
            findDataSource<TestStateDataSource>().onStateChange("written-1", clock.now())
            checkNotNull(embrace.startSpan("left-running"))
            findDataSource<WideLimitStateDataSource>().onStateChange("written-2", clock.now())
            checkNotNull(embrace.startSpan("started-last"))
            persistAfterOneInterval()

            // from here nothing reaches the device, as when the process is killed with writes still waiting
            testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = true
            findDataSource<TestStateDataSource>().onStateChange("never-written", clock.now())
        }
        relaunch {
            val envelope = getSessionEnvelopes(1).single()
            val changeLog = envelope.findChangeLog()

            assertEquals(listOf("written-1"), changeLog.listedValuesOf("test"))
            assertEquals(listOf("written-2"), changeLog.listedValuesOf("test-wide"))
            assertEquals("true", changeLog.attribute("emb.app.state.truncated"))
            assertEquals(Span.Status.ERROR, changeLog.status)
            assertEquals("failure", changeLog.attribute("emb.error_code"))
            // what is there is an unbroken run from where the part opened
            val initial = checkNotNull(changeLog.attribute("emb.app.state.initial_seq")).toLong()
            assertEquals((1..changeLog.listedSequences().size).map { initial + it }, changeLog.listedSequences())
            assertTrue(checkNotNull(changeLog.attributes).none { it.key.orEmpty().startsWith("emb.app.state.final_") })

            val highest = changeLog.listedSequences().last().toString()
            assertEquals(highest, envelope.findSpanByName("left-running").attribute("emb.app.state.end_seq"))
            assertEquals(highest, envelope.findSessionPartSpan().attribute("emb.app.state.end_seq"))
            // nothing is known to have changed under a span that started at that number
            assertEquals(highest, envelope.findSpanByName("started-last").attribute("emb.app.state.seq"))
            assertNull(envelope.findSpanByName("started-last").attribute("emb.app.state.end_seq"))
        }
    }

    @Test
    fun `jvm crash produces a complete state span on the next launch`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession(endInBackground = false) {
                    findDataSource<TestStateDataSource>().onStateChange("before-crash", clock.now())
                    simulateJvmUncaughtException(IllegalStateException("crash"))
                }
            },
        )
        relaunch {
            val changeLog = getSessionEnvelopes(1).single().findChangeLog()
            assertEquals(listOf("before-crash"), changeLog.listedValuesOf("test"))
            assertNull(changeLog.attribute("emb.app.state.truncated"))
            assertEquals(Span.Status.UNSET, changeLog.status)
        }
    }

    @Test
    fun `native crash log gets journal values and stale markers`() {
        lateinit var deadPart: SessionIdsSnapshot
        killActiveSessionPart(instrumentedConfig = NATIVE_CRASH_CONFIG) {
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
            findDataSource<WideLimitStateDataSource>().onStateChange("at-the-crash", clock.now())
            val test = findDataSource<TestStateDataSource>()
            repeat(TEST_STATE_LIMIT + 1) { test.onStateChange("v${it + 1}", clock.now()) }
            persistAfterOneInterval()
        }
        val crash = NativeCrashData(
            nativeCrashId = "dead-process-crash",
            sessionPartId = deadPart.sessionPartId,
            userSessionId = deadPart.userSessionId,
            timestamp = 0L,
            crash = "crash",
            symbols = null,
        )
        val appLogs = FakeLogRecordExporter()
        relaunch(
            instrumentedConfig = NATIVE_CRASH_CONFIG,
            setupAction = { setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now())) },
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("the-new-process", clock.now())
                    embrace.logInfo("of-the-new-process")
                }
            },
        ) {
            val changeLog = getSessionEnvelopes(2).first().findChangeLog()
            val crashLog = getLogEnvelopes(2).map { it.data.logs.orEmpty() }.flatten().single {
                it.attribute("emb.type") == EmbType.System.NativeCrash.value
            }

            assertEquals("at-the-crash", crashLog.packedValues()["test-wide"])
            // the last value the journal lists, which is not the state's last
            assertEquals("v$TEST_STATE_LIMIT", crashLog.packedValues()["test"])
            assertEquals("true", crashLog.attribute("emb.app.state.stale.test"))
            assertNull(crashLog.attribute("emb.app.state.stale.test-wide"))
            assertEquals(changeLog.attribute("emb.app.state.change_limit.test"), TEST_STATE_LIMIT.toString())
            assertTrue(checkNotNull(crashLog.attribute("emb.app.state.seq")).toLong() >= changeLog.listedSequences().last())

            // the app's exporter gets the same values plainly, and no other log of this launch gets the dead process's
            val exported = appLogs.exportedLogs.toList()
            val exportedCrashRecord = exported.single { it.attributes["emb.type"] == EmbType.System.NativeCrash.value }
            val exportedCrash = exportedCrashRecord.attributes
            // the crash log has an explicit event time, so its observed time is the later moment it was emitted
            assertTrue(checkNotNull(exportedCrashRecord.observedTimestamp) > (exportedCrashRecord.timestamp ?: 0L))
            assertEquals(exportedCrashRecord.observedTimestamp.toString(), crashLog.attribute("emb.observed_time_unix_nano"))
            assertEquals("at-the-crash", exportedCrash["emb.app.state.value.test-wide"])
            assertEquals(true, exportedCrash["emb.app.state.stale.test"])
            val ownLog = exported.single { it.body == "of-the-new-process" }.attributes
            assertEquals("the-new-process", ownLog["emb.app.state.value.test"])
            assertEquals("start", ownLog["emb.app.state.value.test-wide"])
        }
    }

    @Test
    fun `unsupported journal version drops the state span and is counted in the next launch's telemetry`() {
        killActiveSessionPart {
            findDataSource<TestStateDataSource>().onStateChange("written", clock.now())
            persistAfterOneInterval()
        }
        relaunch(
            setupAction = {
                // a version of the journal that this SDK does not read
                journalFiles().single().writeBytes(byteArrayOf(0x08, 0x63))
            },
            testCaseAction = { recordSession() },
        ) {
            val (dead, own) = getSessionEnvelopes(2)
            assertNull(dead.findChangeLogOrNull())
            assertNull(dead.findSessionPartSpan().attribute("emb.app.state.end_seq"))
            assertEquals("1", own.findSessionPartSpan().attribute("emb.private.applied_limit.state_journal_unread.drop"))
            assertNull(dead.findSessionPartSpan().attribute("emb.private.applied_limit.state_journal_unread.drop"))
        }
    }

    @Test
    fun `launch with the recorder disabled ignores and deletes a leftover journal`() {
        killActiveSessionPart {
            findDataSource<TestStateDataSource>().onStateChange("written", clock.now())
            checkNotNull(embrace.startSpan("left-running"))
            persistAfterOneInterval()
        }
        relaunch(
            remoteConfig = RemoteConfig(pctMultiFilePersistenceEnabled = 100.0f),
            // the copy of the configuration that the dead process cached would otherwise be the one this launch reads
            setupAction = { File(remoteConfigDir(), PersistedConfig.CACHED_CONFIG_FILE_NAME).delete() },
        ) {
            val envelope = getSessionEnvelopes(1).single()
            assertNull(envelope.findChangeLogOrNull())
            assertNull(envelope.findSpanByName("left-running").attribute("emb.app.state.end_seq"))
            // the journal file was deleted with its directory
            assertTrue(journalFiles().isEmpty())
        }
    }

    @Test
    fun `unsent change records are not replayed to exporters after a restart`() {
        killActiveSessionPart {
            testRule.setup.getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = true
            findDataSource<TestStateDataSource>().onStateChange("never-told", clock.now())
            persistAfterOneInterval()
        }
        val appLogs = FakeLogRecordExporter()
        relaunch(
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = { recordSession() },
        ) {
            val dead = getSessionEnvelopes(2).first()
            // Embrace is sent the change with the dead part
            assertEquals(listOf("never-told"), dead.findChangeLog().listedValuesOf("test"))
            // the app is sent only what this launch records: this fails once a launch replays what a dead one left
            val told = appLogs.exportedLogs.toList().filter { it.eventName == "emb.app.state.change" }
            assertTrue(told.none { it.attributes["emb.app.state.new_value"] == "never-told" })
        }
    }

    /**
     * Records a foreground part that the process dies in the middle of, after [action] has run in it.
     */
    private fun killActiveSessionPart(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        action: EmbraceActionInterface.() -> Unit,
    ) {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession(endInBackground = false) {
                    persistDueWrites()
                    action()
                }
                killProcess()
            },
            assertAction = {
                assertEquals(0, getSessionEnvelopes(0).size)
            },
        )
    }

    /**
     * Starts the next process, which delivers what the previous one left, and runs [assertAction] against what it
     * delivers.
     */
    private fun relaunch(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        remoteConfig: RemoteConfig = stateRecorderRemoteConfig(),
        setupAction: EmbraceSetupInterface.() -> Unit = {},
        preSdkStartAction: EmbracePreSdkStartInterface.() -> Unit = {},
        testCaseAction: EmbraceActionInterface.() -> Unit = {},
        assertAction: EmbracePayloadAssertionInterface.() -> Unit,
    ) {
        testRule.services.networkConnectivityService.close()
        testRule.services.otelSdkConfig.close()
        testRule.services.workerThreadPool.close()
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = remoteConfig,
            setupAction = setupAction,
            preSdkStartAction = preSdkStartAction,
            testCaseAction = testCaseAction,
            assertAction = assertAction,
        )
    }

    private fun EmbraceActionInterface.persistAfterOneInterval() {
        clock.tick(WRITE_INTERVAL_MS)
        persistDueWrites()
    }

    private fun persistDueWrites() {
        PERSISTENCE_WORKERS.forEach { worker ->
            testRule.setup.getFakedWorkerExecutor(worker).runCurrentlyBlocked()
        }
    }

    /**
     * Kills the process: every write still waiting dies with it.
     */
    private fun killProcess() {
        PERSISTENCE_WORKERS.forEach { worker ->
            testRule.setup.getFakedWorkerExecutor(worker).apply {
                blockingMode = true
                shutdownNow()
            }
        }
        testRule.services.intakeService.shutdown()
    }

    /**
     * The state journals of the session parts on the device.
     */
    private fun journalFiles(): List<File> =
        testSdkStorage(ApplicationProvider.getApplicationContext()).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile()
            .walkTopDown()
            .filter { it.name == "state_journal.pb" }
            .toList()

    private fun remoteConfigDir(): File =
        testSdkStorage(ApplicationProvider.getApplicationContext()).dir(SdkDir.REMOTE_CONFIG).toFile()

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
        const val WRITE_INTERVAL_MS = DEFAULT_PERIODIC_CACHE_INTERVAL_MS
        const val TEST_STATE_LIMIT = 100

        val PERSISTENCE_WORKERS = listOf(
            Worker.Background.SessionPersistenceWorker,
            Worker.Background.PeriodicCacheWorker,
        )

        val NATIVE_CRASH_CONFIG = FakeInstrumentedConfig(
            enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
            symbols = createNativeSymbolsForCurrentArch(mapOf("libfoo.so" to "symbol_content")),
        )
    }
}
