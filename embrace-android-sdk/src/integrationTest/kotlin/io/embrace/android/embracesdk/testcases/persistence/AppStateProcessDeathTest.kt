package io.embrace.android.embracesdk.testcases.persistence

import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.assertions.getLogOfType
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.PersistedConfig
import io.embrace.android.embracesdk.internal.config.behavior.DEFAULT_PERIODIC_CACHE_INTERVAL_MS
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.delivery.PayloadType
import io.embrace.android.embracesdk.internal.delivery.StoredTelemetryMetadata
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testcases.features.attr
import io.embrace.android.embracesdk.testcases.features.changesOf
import io.embrace.android.embracesdk.testcases.features.createNativeSymbolsForCurrentArch
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.actions.StoredNativeCrashData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * State delivered on the next launch for a session part whose process died, rebuilt from the files it left behind.
 */
@RunWith(RobolectricTestRunner::class)
internal class AppStateProcessDeathTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(
            workersToFake = listOf(
                Worker.Background.SessionPersistenceWorker,
                Worker.Background.PeriodicCacheWorker,
                Worker.Background.NonIoRegWorker,
                Worker.Background.IoRegWorker,
            ),
        ).apply {
            getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.IoRegWorker).blockingMode = false
        }
    }

    private val enabled = RemoteConfig(
        pctStateCaptureEnabledV2 = 100.0f,
        pctMultiFilePersistenceEnabled = 100.0f,
        pctAppStateEnabled = 100.0f,
    )

    @Test
    fun `a killed part is delivered with every change written before the kill, marked cut short, and running spans get end numbers`() {
        killActiveSessionPart {
            checkNotNull(embrace.startSpan("left-running"))
            report("written-1")
            report("written-2")
            persistAfterOneInterval()
            // the worker never runs again, so anything it had not appended is lost
            testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = true
            report("not-written")
        }
        relaunch {
            val part = getSessionEnvelopes(1).single()
            val changeLog = part.findSpanByName("emb-states")
            assertEquals("true", changeLog.attr("emb.app.state.truncated"))
            assertEquals(Span.Status.ERROR, changeLog.status)
            val written = changeLog.changesOf("test")
            assertEquals(listOf("written-1", "written-2"), written.map { it.attr("emb.app.state.new_value") })

            // the list is contiguous from the start, with nothing missing in the middle
            val seqs = changeLog.events.orEmpty().map { checkNotNull(it.attr("emb.app.state.seq")).toLong() }
            assertEquals(seqs.sorted(), seqs)

            val running = part.findSpanByName("left-running")
            assertEquals(written.last().attr("emb.app.state.seq"), running.attr("emb.app.state.end_seq"))
        }
    }

    @Test
    fun `a part whose process crashed in the JVM is delivered with its full change log`() {
        testRule.runTest(
            persistedRemoteConfig = enabled,
            testCaseAction = {
                recordSession {
                    report("before-crash")
                    simulateJvmUncaughtException(RuntimeException("Boom!"))
                }
            },
        )
        tearDownProcess()
        relaunch {
            val changeLog = getSessionEnvelopes(1).single().findSpanByName("emb-states")
            assertNull(changeLog.attr("emb.app.state.truncated"))
            assertEquals(listOf("before-crash"), changeLog.changesOf("test").map { it.attr("emb.app.state.new_value") })
        }
    }

    @Test
    fun `a native crash log is stamped with the dead process's last listed values, not the current process's`() {
        lateinit var deadPart: SessionIdsSnapshot
        killActiveSessionPart(instrumentedConfig = nativeCrashConfig) {
            report("dead-value")
            persistAfterOneInterval()
            deadPart = testRule.services.sessionIdsProvider.getActiveSessionIds()
        }
        val crash = NativeCrashData(
            nativeCrashId = "dead-process-crash",
            sessionPartId = deadPart.sessionPartId,
            userSessionId = deadPart.userSessionId,
            timestamp = 0L,
            crash = "crash",
            symbols = null,
        )
        relaunch(
            instrumentedConfig = nativeCrashConfig,
            setupAction = { setupFakeNativeCrash(TestPlatformSerializer(), storedNativeCrash(crash, getClock().now())) },
        ) {
            val changeLog = getSessionEnvelopes(1).single().findSpanByName("emb-states")
            val crashLog = getSingleLogEnvelope().getLogOfType(EmbType.System.NativeCrash)
            val packed = checkNotNull(crashLog.attr("emb.app.state.packed"))
            assertTrue(packed, packed.contains("test=dead-value"))
            assertEquals(changeLog.changesOf("test").last().attr("emb.app.state.seq"), crashLog.attr("emb.app.state.seq"))
            assertNull(crashLog.attr("emb.app.state.value.test"))
            // the journal was cut off by the kill, not stopped, and no limit was reached
            assertTrue(crashLog.attributes.orEmpty().none { it.key?.startsWith("emb.app.state.stale.") == true })
        }
    }

    @Test
    fun `a launch with the switch off delivers a dead part without a change log`() {
        killActiveSessionPart {
            report("unread")
            persistAfterOneInterval()
        }
        relaunch(remoteConfig = enabled.copy(pctAppStateEnabled = 0.0f)) {
            val part = getSessionEnvelopes(1).single()
            assertTrue(part.findSpansByName("emb-states").isEmpty())
        }
    }

    private fun EmbraceActionInterface.report(value: String) {
        clock.tick(100)
        findDataSource<TestStateDataSource>().onStateChange(value, clock.now())
    }

    private fun killActiveSessionPart(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        action: EmbraceActionInterface.() -> Unit,
    ) {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = enabled,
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

    private fun relaunch(
        instrumentedConfig: FakeInstrumentedConfig = FakeInstrumentedConfig(),
        remoteConfig: RemoteConfig = enabled,
        setupAction: EmbraceSetupInterface.() -> Unit = {},
        assertAction: EmbracePayloadAssertionInterface.() -> Unit,
    ) {
        tearDownProcess()
        // the reading launch's own switch decides, so config cached by the dying launch is not used
        val storageDir = testSdkStorage(ApplicationProvider.getApplicationContext()).dir(SdkDir.REMOTE_CONFIG).toFile()
        File(storageDir, PersistedConfig.CACHED_CONFIG_FILE_NAME).delete()
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            persistedRemoteConfig = remoteConfig,
            setupAction = setupAction,
            testCaseAction = {},
            assertAction = assertAction,
        )
    }

    private var tornDown = false

    private fun tearDownProcess() {
        if (tornDown) return
        tornDown = true
        testRule.services.networkConnectivityService.close()
        testRule.services.otelSdkConfig.close()
        testRule.services.workerThreadPool.close()
    }

    private fun EmbraceActionInterface.persistAfterOneInterval() {
        clock.tick(DEFAULT_PERIODIC_CACHE_INTERVAL_MS)
        persistDueWrites()
    }

    private fun persistDueWrites() {
        persistenceWorkers.forEach { worker ->
            testRule.setup.getFakedWorkerExecutor(worker).runCurrentlyBlocked()
        }
    }

    private fun killProcess() {
        persistenceWorkers.forEach { worker ->
            testRule.setup.getFakedWorkerExecutor(worker).apply {
                blockingMode = true
                shutdownNow()
            }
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
        val persistenceWorkers = listOf(
            Worker.Background.SessionPersistenceWorker,
            Worker.Background.PeriodicCacheWorker,
        )

        val nativeCrashConfig = FakeInstrumentedConfig(
            enabledFeatures = FakeEnabledFeatureConfig(nativeCrashCapture = true),
            symbols = createNativeSymbolsForCurrentArch(mapOf("libfoo.so" to "symbol_content")),
        )
    }
}
