package io.embrace.android.embracesdk.testcases.features

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.assertions.findSpanSnapshotsOfType
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows

/**
 * Documents current gaps in journaled state capture. Every test asserts the gap as it is today, so it will fail when the
 * gap is closed and should then be swapped for a test of the new behaviour.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStateKnownShortfallsFeatureTest(otelSdkMode: OtelSdkMode) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) { appStateSetup() }

    @Test
    fun `an app that loads no remote config gets nothing of journaled state on what it exports`() {
        val logExporter = FakeLogRecordExporter()
        val spanExporter = FakeSpanExporter()
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(project = FakeProjectConfig(appId = null)),
            setupAction = {
                getFakeErrorHandler().throwOnSdkError = false
            },
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    reportTestState("a")
                    embrace.logInfo("after-a")
                    embrace.startSpan("after-a").stop()
                }
            },
            otelExportAssertion = {
                // the feature is off by default and is enabled only by remote config, which an app without an app id never loads
                val log = logExporter.exportedLogs.single { it.body == "after-a" }
                assertTrue(log.attributes.keys.none { it.startsWith(STATE_STEM) })
                assertTrue(logExporter.exportedLogs.none { it.eventName.orEmpty().startsWith(STATE_STEM) })
                val span = spanExporter.exportedSpans.single { it.name == "after-a" }
                assertTrue(span.attributes.keys.none { it.startsWith(STATE_STEM) })
            },
        )
    }

    @Test
    fun `the older network status and low power spans are still sent beside the journaled states`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(powerSaveCapture = true)),
            persistedRemoteConfig = appStateConfig(),
            testCaseAction = {
                recordSession {
                    setPowerSaveMode(true)
                    clock.tick(1)
                    setPowerSaveMode(false)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.changeLog()
                assertEquals(listOf("low", "normal"), changeLog.changes("power").map { it.attr(NEW_VALUE) }.takeLast(2))
                assertTrue(changeLog.valuesAt(Long.MAX_VALUE).containsKey("network"))

                // the same two conditions are also still sent the way they were before they were states
                assertEquals(1, part.findSpansOfType(EmbType.System.LowPower).size)
                val networkStatus = part.findSpansOfType(EmbType.System.NetworkStatus) +
                    part.findSpanSnapshotsOfType(EmbType.System.NetworkStatus)
                assertTrue(networkStatus.isNotEmpty())
            },
        )
    }

    @Test
    fun `a change made once the process's final session part has ended is not counted anywhere`() {
        testRule.runTest(
            persistedRemoteConfig = appStateConfig(backgroundActivity = false),
            testCaseAction = {
                recordSession {
                    reportTestState("in-last-part")
                }
                reportTestState("after-last-part-1")
                reportTestState("after-last-part-2")
            },
            assertAction = {
                val listed = getSingleSessionEnvelope().changeLog().changes(TEST_STATE).map { it.attr(NEW_VALUE) }
                assertEquals(listOf("in-last-part"), listed)
            },
        )

        testRule.relaunch(
            remoteConfig = appStateConfig(backgroundActivity = false),
            testCaseAction = {
                recordSession {
                    reportTestState("in-next-launch")
                }
            },
            assertAction = {
                // the next launch's first part counts that launch's own first value, and nothing of the launch before it
                val changeLog = getSingleSessionEnvelope().changeLog()
                assertEquals("1", changeLog.attr(NOT_IN_SESSION_COUNT + TEST_STATE))
                assertEquals("UNKNOWN", changeLog.attr(INITIAL_VALUE + TEST_STATE))
                assertEquals(listOf("in-next-launch"), changeLog.changes(TEST_STATE).map { it.attr(NEW_VALUE) })
                assertTrue(changeLog.attributes.orEmpty().none { it.data.orEmpty().startsWith("after-last-part") })
            },
        )
    }

    @Test
    fun `the events of a part whose process died never reach the app's exporters`() {
        val deadLaunchExporter = FakeLogRecordExporter()
        testRule.runTest(
            persistedRemoteConfig = appStateConfig(),
            preSdkStartAction = {
                embrace.addLogRecordExporter(deadLaunchExporter)
            },
            testCaseAction = {
                recordSession(endInBackground = false) {
                    // the change is written, and the process dies before its event is handed to the app's exporters
                    testRule.setup.getFakedWorkerExecutor(Worker.Background.StateEventWorker).blockingMode = true
                    reportTestState("written-not-handed-over")
                }
                testRule.killProcess()
            },
            assertAction = {
                assertEquals(0, getSessionEnvelopes(0).size)
            },
        )

        val nextLaunchExporter = FakeLogRecordExporter()
        testRule.relaunch(
            preSdkStartAction = {
                embrace.addLogRecordExporter(nextLaunchExporter)
            },
            assertAction = {
                // a later launch includes the change in the dead part's change log
                val changeLog = getSessionEnvelopes(1).single().changeLog()
                assertEquals(listOf("written-not-handed-over"), changeLog.changes(TEST_STATE).map { it.attr(NEW_VALUE) })
            },
            otelExportAssertion = {
                // and no exporter of the app's, in either launch, is ever handed an event for it
                val exported = deadLaunchExporter.exportedLogs + nextLaunchExporter.exportedLogs
                assertTrue(exported.none { it.attributes[NEW_VALUE] == "written-not-handed-over" })
            },
        )
    }

    private fun EmbraceActionInterface.reportTestState(value: String) {
        findDataSource<TestStateDataSource>().onStateChange(value, clock.now())
    }

    private fun setPowerSaveMode(powerSaveModeEnabled: Boolean) {
        val application = ApplicationProvider.getApplicationContext() as Application
        val powerManager = application.getSystemService(Context.POWER_SERVICE) as PowerManager
        Shadows.shadowOf(powerManager).setIsPowerSaveMode(powerSaveModeEnabled)
        application.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
