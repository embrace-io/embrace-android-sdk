package io.embrace.android.embracesdk.testcases.features.state

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectionType
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.opentelemetry.kotlin.logging.SeverityNumber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows

/**
 * When v2 runs, and what is sent where it does not: its own switch, the switches it depends on, and what changes whatever the switch.
 */
@RunWith(AndroidJUnit4::class)
internal class StateSwitchTest : StateV2TestBase() {

    @Test
    fun `v2 disabled leaves the v1 payload unchanged with no v2 output or files`() {
        var journalsDuringPart = -1
        testRule.runTest(
            persistedRemoteConfig = V2_OFF,
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("v1-value", clock.now())
                    embrace.logInfo("in the part")
                    embrace.startSpan("in the part").stop()
                    journalsDuringPart = journalFiles().size
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                assertTrue(envelope.data.spans.orEmpty().any { it.name == "emb-state-test" })
                assertNoV2(envelope, allLogs())
                assertEquals("v1-value", allLogs().single { it.body == "in the part" }.attribute("emb.state.test"))
                assertEquals(0, journalsDuringPart)
            },
        )
    }

    @Test
    fun `v2 writes a journal file into the part directory`() {
        var journalsDuringPart = -1
        testRule.runTest(
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    reportTestV2("first")
                    journalsDuringPart = journalFiles().size
                }
            },
            assertAction = {
                getSingleSessionEnvelope().changeLog()
                assertEquals(1, journalsDuringPart)
            },
        )
    }

    @Test
    fun `v2 defaults to disabled`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(pctMultiFilePersistenceEnabled = 100f),
            testCaseAction = {
                recordSession { embrace.logInfo("in the part") }
            },
            assertAction = {
                assertNoV2(getSingleSessionEnvelope(), allLogs())
            },
        )
    }

    @Test
    fun `v1 state capture disabled also disables v2`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON.copy(pctStateCaptureEnabledV2 = 0f),
            testCaseAction = {
                recordSession { embrace.logInfo("in the part") }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                assertNoV2(envelope, allLogs())
                assertTrue(envelope.data.spans.orEmpty().none { it.name?.startsWith("emb-state-") == true })
            },
        )
    }

    @Test
    fun `single-file part storage disables v2 and keeps v1`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON.copy(pctMultiFilePersistenceEnabled = 0f),
            testCaseAction = {
                recordSession { embrace.logInfo("in the part") }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                assertNoV2(envelope, allLogs())
                assertTrue(envelope.data.spans.orEmpty().any { it.name == "emb-state-test" })
            },
        )
    }

    @Test
    fun `caller-timed logs get observed time and app values for that key are stripped with v2 on`() {
        assertLoggedTime(V2_ON)
    }

    @Test
    fun `caller-timed logs get observed time and app values for that key are stripped with v2 off`() {
        assertLoggedTime(V2_OFF)
    }

    @Test
    fun `partial v2 rollout adds its code to pct_rollouts where v2 is active`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON.copy(pctStateCaptureV2Enabled = 99.99f),
            testCaseAction = {
                recordSession()
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                envelope.changeLog()
                assertTrue(checkNotNull(envelope.resource?.extras?.get("pct_rollouts")).split(";").contains("ast"))
            },
        )
    }

    @Test
    fun `partial rollout code is omitted from pct_rollouts where v2 cannot run`() {
        testRule.runTest(
            persistedRemoteConfig = V2_ON.copy(pctMultiFilePersistenceEnabled = 0f, pctStateCaptureV2Enabled = 99.99f),
            testCaseAction = {
                recordSession()
            },
            assertAction = {
                val rollouts = getSingleSessionEnvelope().resource?.extras?.get("pct_rollouts").orEmpty()
                assertFalse(rollouts.split(";").contains("ast"))
            },
        )
    }

    @Test
    fun `apps without an app id see no v2 data in exports`() {
        val logExporter = FakeLogRecordExporter()
        val spanExporter = FakeSpanExporter()
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(project = FakeProjectConfig(appId = null)),
            persistedRemoteConfig = V2_ON,
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    embrace.logInfo("in the part")
                    embrace.startSpan("in the part").stop()
                }
            },
            otelExportAssertion = {
                val log = logExporter.exportedLogs.single { it.body == "in the part" }
                assertTrue(log.attributes.keys.none { it.startsWith("emb.app.state.") })
                assertTrue(logExporter.exportedLogs.none { it.eventName?.startsWith("emb.app.state.") == true })
                val span = spanExporter.exportedSpans.single { it.name == "in the part" }
                assertTrue(span.attributes.keys.none { it.startsWith("emb.app.state.") })
            },
        )
    }

    @Test
    fun `legacy network and power spans are still produced alongside v2`() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        val powerManager = Shadows.shadowOf(application.getSystemService(Context.POWER_SERVICE) as PowerManager)
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(networkConnectivityCapture = true, powerSaveCapture = true),
            ),
            persistedRemoteConfig = V2_ON,
            testCaseAction = {
                recordSession {
                    simulateConnectionTypeChange(ConnectionType.WIFI, true)
                    listOf(true, false).forEach { saving ->
                        powerManager.setIsPowerSaveMode(saving)
                        application.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                        clock.tick(1000)
                    }
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val spanNames = envelope.data.spans.orEmpty().mapNotNull { it.name }
                assertTrue(spanNames.contains("emb-network-status"))
                assertTrue(spanNames.contains("emb-device-low-power"))
                val changeLog = envelope.changeLog()
                assertEquals("wifi", changeLog.changesOf("network").last().attribute("emb.app.state.new_value"))
                assertEquals(listOf("low", "normal"), changeLog.changesOf("power").map { it.attribute("emb.app.state.new_value") })
            },
        )
    }

    private fun assertLoggedTime(remoteConfig: RemoteConfig) {
        val exporter = FakeLogRecordExporter()
        var handledAtMs = 0L
        testRule.runTest(
            persistedRemoteConfig = remoteConfig,
            preSdkStartAction = { embrace.addLogRecordExporter(exporter) },
            testCaseAction = {
                recordSession {
                    val logger = embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger")
                    val givenMs = clock.now() - 5000
                    handledAtMs = clock.now()
                    logger.emit(body = "given a time", timestamp = givenMs.millisToNanos(), severityNumber = SeverityNumber.INFO) {
                        setStringAttribute("emb.observed_time_unix_nano", "set by the app")
                    }
                    logger.emit(body = "given no time", severityNumber = SeverityNumber.INFO)
                    embrace.logInfo("the SDK's own")
                }
            },
            assertAction = {
                getSingleSessionEnvelope()
                val logs = allLogs()
                assertEquals("${handledAtMs.millisToNanos()}", logs.single { it.body == "given a time" }.attribute(OBSERVED))
                assertNull(logs.single { it.body == "given no time" }.attribute(OBSERVED))
                assertNull(logs.single { it.body == "the SDK's own" }.attribute(OBSERVED))
                assertEquals("set by the app", exporter.exportedLogs.single { it.body == "given a time" }.attributes[OBSERVED])
                assertEquals(handledAtMs.millisToNanos(), exporter.exportedLogs.single { it.body == "the SDK's own" }.observedTimestamp)
            },
        )
    }

    private fun assertNoV2(envelope: Envelope<SessionPartPayload>, logs: List<Log>) {
        assertTrue(envelope.data.spans.orEmpty().none { it.name == "emb-states" })
        envelope.data.spans.orEmpty().forEach { span ->
            assertTrue(span.name, span.attributes.orEmpty().none { it.key?.startsWith("emb.app.state.") == true })
        }
        assertNull(envelope.findSessionPartSpan().attribute("emb.private.applied_limit.state_declaration.drop"))
        logs.forEach { log -> assertTrue(log.attributes.orEmpty().none { it.key?.startsWith("emb.app.state.") == true }) }
        assertFalse(envelope.resource?.extras?.get("pct_rollouts").orEmpty().contains("ast"))
    }

    private fun EmbracePayloadAssertionInterface.allLogs(): List<Log> = getLogEnvelopes(1).flatMap { it.data.logs.orEmpty() }

    /**
     * Every journal in the folders of the parts persisted so far.
     */
    private fun journalFiles() = testSdkStorage(ApplicationProvider.getApplicationContext())
        .dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile()
        .walkTopDown().filter { it.name == "state_journal.pb" }.toList()

    private companion object {
        const val OBSERVED = "emb.observed_time_unix_nano"
    }
}
