package io.embrace.android.embracesdk.testcases.features.state

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.assertions.findSpanOfType
import io.embrace.android.embracesdk.assertions.findSpanSnapshotsOfType
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectionType
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
internal class StateOlderSourcesTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = stateCaptureTestRule()

    @Test
    fun `legacy network status and low power telemetry keeps being sent alongside the new states`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(powerSaveCapture = true)),
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    clock.tick(1_000)
                    simulateConnectionTypeChange(ConnectionType.WIFI, legacyBehavior = true)
                    clock.tick(1_000)
                    setPowerSaveMode(true)
                    clock.tick(1_000)
                    setPowerSaveMode(false)
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val networkStatus = envelope.findSpansOfType(EmbType.System.NetworkStatus) +
                    envelope.findSpanSnapshotsOfType(EmbType.System.NetworkStatus)
                assertTrue(networkStatus.size >= 2)
                envelope.findSpanOfType(EmbType.System.LowPower)

                val changeLog = envelope.stateChangeLog()
                assertTrue(changeLog.stateChanges("network").isNotEmpty())
                assertEquals(2, changeLog.stateChanges("power").size)
            },
        )
    }

    private fun setPowerSaveMode(enabled: Boolean) {
        val application = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(application.getSystemService(Context.POWER_SERVICE) as PowerManager).setIsPowerSaveMode(enabled)
        application.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
}
