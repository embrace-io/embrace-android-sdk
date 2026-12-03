package io.embrace.android.embracesdk.testcases.state

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectionType
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.findChangeLog
import io.embrace.android.embracesdk.testframework.assertions.findChangeLogOrNull
import io.embrace.android.embracesdk.testframework.assertions.listedValuesOf
import io.embrace.android.embracesdk.testframework.assertions.stateRecorderRemoteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

/**
 * What decides whether states are recorded through the state recorder, and that nothing of it shows where they are not.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateSwitchTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        // a part's files are written as they are asked for, so a test can look for one while its part is in progress
        EmbraceSetupInterface(workersToFake = listOf(Worker.Background.SessionPersistenceWorker)).apply {
            getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = false
        }
    }

    private lateinit var appLogs: FakeLogRecordExporter
    private lateinit var appSpans: FakeSpanExporter

    @Before
    fun setUp() {
        appLogs = FakeLogRecordExporter()
        appSpans = FakeSpanExporter()
    }

    @Test
    fun `default config keeps per-state spans and emits no recorder attributes`() {
        var journalsWritten = 0
        testRule.runTest(
            // everything the recorder needs but its own switch, which is off unless it is turned on
            persistedRemoteConfig = RemoteConfig(pctMultiFilePersistenceEnabled = 100.0f),
            preSdkStartAction = {
                embrace.addLogRecordExporter(appLogs)
                embrace.addSpanExporter(appSpans)
            },
            testCaseAction = {
                recordSession {
                    embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger").emit(body = "the-app's-own") {
                        setStringAttribute("emb.observed_time_unix_nano", "spoofed")
                    }
                    useStates()
                    journalsWritten = journalFileCount()
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val logs = getSingleLogEnvelope()
                // an app-set observed time attribute is dropped from the Embrace payload
                assertNull(logs.getLogs { it.body == "the-app's-own" }.single().attribute("emb.observed_time_unix_nano"))
                assertEquals(
                    "spoofed",
                    appLogs.exportedLogs.toList().single { it.body == "the-app's-own" }.attributes["emb.observed_time_unix_nano"],
                )
                assertRecordedAsBefore(envelope, logs.getLastLog())
                assertEquals(0, journalsWritten)
                assertFalse(envelope.rollouts().contains("ast"))
                // reportState is a no-op here and is not tracked as api usage
                assertNull(envelope.findSessionPartSpan().attribute("emb.usage.report_state"))
            },
        )
    }

    @Test
    fun `partial rollout enables the recorder and reports its rollout code`() {
        testRule.runTest(
            // short of every device, since a device says which rollouts it is in only while they are partial
            persistedRemoteConfig = stateRecorderRemoteConfig().copy(pctStateV2Enabled = PARTIAL_ROLLOUT),
            // a device id that falls inside any partial rollout
            setupAction = { getStore().editAndCommit { putString("io.embrace.deviceid", FIRST_IN_ANY_ROLLOUT) } },
            testCaseAction = {
                recordSession {
                    useStates()
                    assertEquals(1, journalFileCount())
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                assertEquals(listOf("a", "hosted"), envelope.findChangeLog().listedValuesOf("test"))
                assertTrue(envelope.rollouts().contains("ast"))
            },
        )
    }

    @Test
    fun `disabling state capture disables the recorder too`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig().copy(pctStateCaptureEnabledV2 = 0.0f),
            testCaseAction = {
                recordSession {
                    embrace.logInfo("after-a")
                    checkNotNull(embrace.startSpan("a-span")).stop()
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                assertTrue(envelope.findSpansOfType(EmbType.State).isEmpty())
                assertNothingOfTheRecorder(envelope, getSingleLogEnvelope().getLastLog())
                assertFalse(envelope.rollouts().contains("ast"))
            },
        )
    }

    @Test
    fun `single-file persistence keeps per-state spans regardless of the flag`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig().copy(pctMultiFilePersistenceEnabled = 0.0f),
            preSdkStartAction = {
                embrace.addLogRecordExporter(appLogs)
                embrace.addSpanExporter(appSpans)
            },
            testCaseAction = {
                recordSession {
                    useStates()
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                assertRecordedAsBefore(envelope, getSingleLogEnvelope().getLastLog())
                assertFalse(envelope.rollouts().contains("ast"))
            },
        )
    }

    @Test
    fun `otel-only app exports no recorder attributes while the flag defaults to off`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(project = FakeProjectConfig(appId = null)),
            // such an app never loads this: it is here to show that the switch it holds is not read
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            setupAction = { getFakeErrorHandler().throwOnSdkError = false },
            preSdkStartAction = {
                embrace.addLogRecordExporter(appLogs)
                embrace.addSpanExporter(appSpans)
            },
            testCaseAction = {
                recordSession {
                    useStates()
                }
            },
            assertAction = {
                assertEquals(0, getSessionEnvelopes(0).size)
            },
            otelExportAssertion = {
                awaitSpans(1) { it.name == "a-span" }
                awaitLogs(1) { it.bodyValue?.asString() == "after-a" }
                // this fails once the switch is on for an app that loads no remote configuration
                assertNoRecorderAttributesExported()
            },
        )
    }

    @Test
    fun `network status and low power spans coexist with recorded states`() {
        val application = ApplicationProvider.getApplicationContext() as Application
        val powerManager = Shadows.shadowOf(application.getSystemService(Context.POWER_SERVICE) as PowerManager)
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(powerSaveCapture = true)),
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    simulateConnectionTypeChange(ConnectionType.WIFI, true)
                    listOf(true, false).forEach { powerSaving ->
                        powerManager.setIsPowerSaveMode(powerSaving)
                        application.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                        clock.tick(1_000)
                    }
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.findChangeLog()
                assertEquals("wifi", changeLog.listedValuesOf("network").last())
                assertEquals(listOf("low", "normal"), changeLog.listedValuesOf("power"))

                // the same two conditions are still sent the older way: this fails once those sources are retired
                assertEquals(1, envelope.findSpansOfType(EmbType.System.LowPower).size)
                assertTrue(envelope.findSpansOfType(EmbType.System.NetworkStatus).isNotEmpty())
            },
        )
    }

    private fun EmbraceActionInterface.useStates() {
        findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
        EmbraceInternalApi.internalInterface.reportState("test", "hosted", clock.now())
        embrace.logInfo("after-a")
        checkNotNull(embrace.startSpan("a-span")).stop()
    }

    private fun assertRecordedAsBefore(envelope: Envelope<SessionPartPayload>, sentLog: Log) {
        // per-state spans exist, and the hosted report had no effect
        val stateSpans = envelope.findSpansOfType(EmbType.State)
        assertTrue(stateSpans.any { it.name == "emb-state-test" })
        assertTrue(stateSpans.none { span -> span.events.orEmpty().any { it.attribute("emb.state.new_value") == "hosted" } })
        assertEquals("a", sentLog.attribute("emb.state.test"))
        assertNothingOfTheRecorder(envelope, sentLog)
        assertNoRecorderAttributesExported()
    }

    private fun assertNothingOfTheRecorder(envelope: Envelope<SessionPartPayload>, sentLog: Log) {
        assertNull(envelope.findChangeLogOrNull())
        envelope.data.spans.orEmpty().forEach { span ->
            assertTrue(span.name, span.attributes.orEmpty().none { it.key.orEmpty().startsWith(STEM) })
        }
        assertTrue(sentLog.attributes.orEmpty().none { it.key.orEmpty().startsWith(STEM) })
        assertNull(envelope.findSpanByName("a-span").attribute("emb.app.state.seq"))
    }

    private fun assertNoRecorderAttributesExported() {
        assertTrue(appLogs.exportedLogs.toList().none { log -> log.attributes.keys.any { it.startsWith(STEM) } })
        assertTrue(appLogs.exportedLogs.toList().none { it.eventName.orEmpty().startsWith(STEM) })
        assertTrue(appSpans.exportedSpans.toList().none { span -> span.attributes.keys.any { it.startsWith(STEM) } })
    }

    private fun Envelope<SessionPartPayload>.rollouts(): List<String> =
        resource?.extras?.get("pct_rollouts").orEmpty().split(";")

    private fun journalFileCount(): Int =
        testSdkStorage(ApplicationProvider.getApplicationContext()).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile()
            .walkTopDown()
            .count { it.name == "state_journal.pb" }

    private companion object {
        const val STEM = "emb.app.state."
        const val PARTIAL_ROLLOUT = 50.0f
        const val FIRST_IN_ANY_ROLLOUT = "00000000000000000000000000000000"
    }
}
