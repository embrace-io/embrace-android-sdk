package io.embrace.android.embracesdk.testcases.features.appstate

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectionType
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows
import java.io.File

/**
 * Which implementation of state runs, as chosen by remote config and the OpenTelemetry implementation. These tests run on
 * both implementations.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStateSwitchTest(private val otelSdkMode: OtelSdkMode) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) {
        appStateSetup(alsoFaked = listOf(Worker.Background.SessionPersistenceWorker)).apply {
            getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = false
        }
    }

    @Test
    fun `with the switch off each state is sent as a span and nothing of recorded state is sent`() {
        runAndAssertOldBehaviour(RemoteConfig())
    }

    @Test
    fun `with the recording switch on but state capture off no state is sent in either form`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                pctStateV2Enabled = 100f,
                pctStateCaptureEnabledV2 = 0f,
                pctMultiFilePersistenceEnabled = 100f,
            ),
            testCaseAction = {
                // no state data source exists while state capture is off, so the connectivity state is what would change
                recordSession {
                    simulateConnectionTypeChange(ConnectionType.WIFI, true)
                    embrace.logInfo("a log")
                    checkNotNull(embrace.startSpan("a span")).stop()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertEquals(emptyList<String>(), part.stateSpanNames())
                assertEquals(emptyList<String>(), part.stateAttributeKeys())
                assertEquals(emptyList<String>(), getSingleLogEnvelope().data.logs.orEmpty().flatMap { it.stateAttributeKeys() })
            },
        )
    }

    @Test
    fun `on the compat implementation the full switch config keeps each state as a span`() {
        assumeTrue("the compat implementation is the one under test", otelSdkMode == OtelSdkMode.COMPAT)
        runAndAssertOldBehaviour(recordedStateConfig(), expectJournal = false)
    }

    @Test
    fun `on the Kotlin implementation the part's directory holds a state journal while the part runs`() {
        assumeRecordedState(otelSdkMode)
        var filesWhileRunning: List<String> = emptyList()
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                recordSession {
                    embrace.logInfo("a log")
                    filesWhileRunning = partDirectoryFiles()
                }
            },
            assertAction = {
                assertTrue("files found: $filesWhileRunning", STATE_JOURNAL_FILE in filesWhileRunning)
                assertEquals(emptyList<String>(), getSingleSessionEnvelope().oldStateSpanNames())
            },
        )
    }

    @Test
    fun `with the recording switch on but multi-file persistence off each state is sent as a span and nothing of recorded state is sent`() {
        runAndAssertOldBehaviour(recordedStateConfig().copy(pctMultiFilePersistenceEnabled = 0f))
    }

    @Test
    fun `the ast rollout code appears in the envelope resource only when recorded state is active`() {
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig().copy(pctStateV2Enabled = 99.99f),
            testCaseAction = { recordSession { embrace.logInfo("rollout") } },
            assertAction = {
                val rollouts = rolloutsOf(getSingleSessionEnvelope())
                // the compat mode never builds the recorder
                assertEquals(otelSdkMode == OtelSdkMode.REGULAR, STATE_ROLLOUT in rollouts)
            },
        )
    }

    @Test
    fun `the ast rollout code is absent when state capture is off even if the device is selected`() {
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig().copy(pctStateV2Enabled = 99.99f, pctStateCaptureEnabledV2 = 0f),
            testCaseAction = { recordSession { embrace.logInfo("rollout") } },
            assertAction = {
                assertTrue(STATE_ROLLOUT !in rolloutsOf(getSingleSessionEnvelope()))
            },
        )
    }

    private fun rolloutsOf(part: Envelope<SessionPartPayload>): List<String> =
        part.resource?.extras?.get("pct_rollouts")?.split(";").orEmpty()

    @Test
    fun `the older low power span is still sent beside the power state`() {
        assumeRecordedState(otelSdkMode)
        val application = ApplicationProvider.getApplicationContext<Application>()
        val shadowPowerManager = Shadows.shadowOf(application.getSystemService(Context.POWER_SERVICE) as PowerManager)
        val shadowMainLooper = Shadows.shadowOf(Looper.getMainLooper())
        fun setPowerSaveMode(enabled: Boolean) {
            shadowPowerManager.setIsPowerSaveMode(enabled)
            application.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
            shadowMainLooper.idle()
        }
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(powerSaveCapture = true)),
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                recordSession {
                    setPowerSaveMode(true)
                    clock.tick(3000)
                    setPowerSaveMode(false)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val lowPower = part.findSpansOfType(EmbType.System.LowPower).single()
                assertEquals("emb-device-low-power", lowPower.name)
                assertEquals("sys.low_power", lowPower.attr("emb.type"))
                val power = part.changeLog().listedChanges().filter { it.name == "power" }.map { it.value }
                val low = SchemaType.PowerState.PowerMode.LOW.toString()
                val normal = SchemaType.PowerState.PowerMode.NORMAL.toString()
                assertEquals(listOf(low, normal), power.takeLast(2))
            },
        )
    }

    @Test
    fun `an app without an app id and with only its own exporters receives no recorded state attributes`() {
        val spanExporter = FakeSpanExporter()
        val logExporter = FakeLogRecordExporter()
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(project = FakeProjectConfig(appId = null)),
            persistedRemoteConfig = recordedStateConfig(),
            attachTestExporters = false,
            setupAction = { getFakeErrorHandler().throwOnSdkError = false },
            preSdkStartAction = {
                embrace.addSpanExporter(spanExporter)
                embrace.addLogRecordExporter(logExporter)
            },
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("changed", clock.now())
                    embrace.logInfo("a log")
                    checkNotNull(embrace.startSpan("a span")).stop()
                }
            },
            otelExportAssertion = {
                assertTrue(spanExporter.exportedSpans.any { it.name == "a span" })
                assertTrue(logExporter.exportedLogs.any { it.body == "a log" })
                val keys = spanExporter.exportedSpans.flatMap { it.attributes.keys } +
                    logExporter.exportedLogs.flatMap { it.attributes.keys }
                assertEquals(emptyList<String>(), keys.filter { it.startsWith(AppStateKeys.STEM) })
                assertEquals(0, spanExporter.exportedSpans.count { it.name == AppStateKeys.CHANGE_LOG_SPAN })
                val eventNames = logExporter.exportedLogs.mapNotNull { it.eventName }
                assertEquals(emptyList<String>(), eventNames.filter { it.startsWith(AppStateKeys.STEM) })
            },
        )
    }

    @Test
    fun `the older network status span is still sent beside the network state`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                recordSession {
                    clock.tick(100)
                    simulateConnectionTypeChange(ConnectionType.WIFI, true)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val status = part.findSpansOfType(EmbType.System.NetworkStatus).single()
                assertEquals("emb-network-status", status.name)
                val network = part.changeLog().listedChanges().filter { it.name == "network" }
                assertEquals(listOf("wifi"), network.map { it.value })
            },
        )
    }

    private fun runAndAssertOldBehaviour(config: RemoteConfig, expectJournal: Boolean = false) {
        var filesWhileRunning: List<String> = emptyList()
        testRule.runTest(
            persistedRemoteConfig = config,
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("changed", clock.now())
                    embrace.logInfo("a log")
                    checkNotNull(embrace.startSpan("a span")).stop()
                    filesWhileRunning = partDirectoryFiles()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertTrue(part.oldStateSpanNames().contains("emb-state-test"))
                assertEquals(0, part.data.spans.orEmpty().count { it.name == AppStateKeys.CHANGE_LOG_SPAN })
                assertEquals(emptyList<String>(), part.appStateAttributeKeys())
                val logs = getSingleLogEnvelope().data.logs.orEmpty()
                assertEquals(emptyList<String>(), logs.flatMap { log -> log.attributes.keys().filter { it.startsWith(AppStateKeys.STEM) } })
                assertEquals(expectJournal, STATE_JOURNAL_FILE in filesWhileRunning)
            },
        )
    }

    private fun partDirectoryFiles(): List<String> {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val root = testSdkStorage(ctx).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile()
        return (root.listFiles() ?: emptyArray<File>())
            .filter { it.isDirectory && SessionPartDirectory.fromDirName(it.name) != null }
            .flatMap { it.list()?.toList().orEmpty() }
    }

    private fun Envelope<SessionPartPayload>.allSpans() = data.spans.orEmpty() + data.spanSnapshots.orEmpty()

    /** The old per-state spans: `emb-state-<name>`. */
    private fun Envelope<SessionPartPayload>.oldStateSpanNames(): List<String> =
        allSpans().mapNotNull { it.name }.filter { it.startsWith(AppStateKeys.CHANGE_LOG_EVENT_PREFIX) }

    /** Any span of the new form or the old. */
    private fun Envelope<SessionPartPayload>.stateSpanNames(): List<String> =
        allSpans().mapNotNull { it.name }.filter { it.startsWith("emb-state") }

    private fun Envelope<SessionPartPayload>.appStateAttributeKeys(): List<String> =
        allSpans().flatMap { span -> span.attributes.keys().filter { it.startsWith(AppStateKeys.STEM) } }

    private fun Envelope<SessionPartPayload>.stateAttributeKeys(): List<String> =
        allSpans().flatMap { span -> span.attributes.keys().filter(::isStateAttribute) }

    private fun Log.stateAttributeKeys(): List<String> = attributes.keys().filter(::isStateAttribute)

    internal companion object {
        private const val STATE_ROLLOUT = "ast"

        private const val STATE_JOURNAL_FILE = "state_journal.bin"

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
