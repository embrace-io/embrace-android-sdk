package io.embrace.android.embracesdk.internal.config.behavior

import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.config.remote.OtelKotlinSdkConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Red-team tests for which OTel SDK is selected (C6, cases 1.2 to 1.5).
 * Belongs at embrace-android-config/src/test/kotlin/io/embrace/android/embracesdk/internal/config/behavior/.
 */
internal class RedTeamOtelSdkSelectionTest {

    // 1.2: local false, no remote value
    @Test
    fun `C6 1_2 local false with no remote value selects compat`() {
        assertFalse(behavior(localEnabled = false, pct = null).shouldUseKotlinSdk())
    }

    // 1.3: OtelBehavior KDoc: the remote value decides when present
    @Test
    fun `C6 1_3 remote 100 overrides local false`() {
        assertTrue(behavior(localEnabled = false, pct = 100f).shouldUseKotlinSdk())
    }

    // 1.4
    @Test
    fun `C6 1_4 remote 0 overrides local true`() {
        assertFalse(behavior(localEnabled = true, pct = 0f).shouldUseKotlinSdk())
    }

    // 1.5: a device is in or out of a partial rollout by its ID alone, whatever the local value, and once in stays in as the
    // percentage grows
    @Test
    fun `C6 1_5 partial rollout is decided by the device and is monotonic`() {
        listOf(DEVICE_LOW, DEVICE_HIGH).forEach { deviceId ->
            val decisions = (1..99).map { pct ->
                val whenLocalTrue = behavior(localEnabled = true, pct = pct.toFloat(), deviceId = deviceId).shouldUseKotlinSdk()
                val whenLocalFalse = behavior(localEnabled = false, pct = pct.toFloat(), deviceId = deviceId).shouldUseKotlinSdk()
                assertEquals("the local value changed a remote decision at $pct", whenLocalTrue, whenLocalFalse)
                whenLocalTrue
            }
            assertEquals("not monotonic for $deviceId", decisions.sorted(), decisions)
        }
        assertTrue(behavior(localEnabled = false, pct = 1f, deviceId = DEVICE_LOW).shouldUseKotlinSdk())
        assertFalse(behavior(localEnabled = true, pct = 99f, deviceId = DEVICE_HIGH).shouldUseKotlinSdk())
    }

    // 1.5: a device ID that cannot be normalized is outside every partial rollout but inside a full one
    @Test
    fun `C6 1_5 device id that cannot be normalized`() {
        assertFalse(behavior(localEnabled = true, pct = 99f, deviceId = "").shouldUseKotlinSdk())
        assertTrue(behavior(localEnabled = false, pct = 100f, deviceId = "").shouldUseKotlinSdk())
    }

    private fun behavior(localEnabled: Boolean, pct: Float?, deviceId: String = DEVICE_LOW) = OtelBehaviorImpl(
        thresholdCheck = BehaviorThresholdCheck { deviceId },
        local = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(otelKotlinSdkEnabled = localEnabled)),
        remote = pct?.let { RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = it)) },
    )

    private companion object {
        // the last six hex digits decide the rollout group: 000000 is the lowest, FFFFFF the highest
        const val DEVICE_LOW = "07D85B44E4E245F4A30E559BFC000000"
        const val DEVICE_HIGH = "07D85B44E4E245F4A30E559BFCFFFFFF"
    }
}
