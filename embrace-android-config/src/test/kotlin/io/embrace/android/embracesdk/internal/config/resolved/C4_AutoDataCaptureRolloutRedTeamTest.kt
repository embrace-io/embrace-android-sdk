// Target path: embrace-android-config/src/test/kotlin/io/embrace/android/embracesdk/internal/config/resolved/C4_AutoDataCaptureRolloutRedTeamTest.kt
// Run command: ./gradlew :embrace-android-config:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.config.resolved.C4_AutoDataCaptureRolloutRedTeamTest"
package io.embrace.android.embracesdk.internal.config.resolved

import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Covers C4 edge case 29: pctActivityProcessLifecycleTrackerEnabled at 0, between 0 and 100, 100, and out of range.
internal class C4_AutoDataCaptureRolloutRedTeamTest {

    private val localDefaultTrue = FakeInstrumentedConfig(
        enabledFeatures = FakeEnabledFeatureConfig(activityProcessLifecycleTracker = true),
    )

    @Test
    fun `remote pct 0 disables activity process lifecycle tracker even when local is true`() {
        val resolved = resolveAutoDataCapture(
            local = localDefaultTrue,
            remote = RemoteConfig(pctActivityProcessLifecycleTrackerEnabled = 0f),
            bucket = lazyOf(1f),
        )
        assertFalse(resolved.activityProcessLifecycleTrackerEnabled)
    }

    @Test
    fun `remote pct between 0 and 100 compares against device bucket`() {
        val inBucket = resolveAutoDataCapture(
            local = localDefaultTrue,
            remote = RemoteConfig(pctActivityProcessLifecycleTrackerEnabled = 50f),
            bucket = lazyOf(50f),
        )
        val outOfBucket = resolveAutoDataCapture(
            local = localDefaultTrue,
            remote = RemoteConfig(pctActivityProcessLifecycleTrackerEnabled = 50f),
            bucket = lazyOf(50.1f),
        )
        assertTrue(inBucket.activityProcessLifecycleTrackerEnabled)
        assertFalse(outOfBucket.activityProcessLifecycleTrackerEnabled)
    }

    @Test
    fun `remote pct out of range disables activity process lifecycle tracker`() {
        val negative = resolveAutoDataCapture(
            local = localDefaultTrue,
            remote = RemoteConfig(pctActivityProcessLifecycleTrackerEnabled = -1f),
            bucket = lazyOf(1f),
        )
        val overHundred = resolveAutoDataCapture(
            local = localDefaultTrue,
            remote = RemoteConfig(pctActivityProcessLifecycleTrackerEnabled = 101f),
            bucket = lazyOf(1f),
        )
        assertFalse(negative.activityProcessLifecycleTrackerEnabled)
        assertFalse(overHundred.activityProcessLifecycleTrackerEnabled)
    }
}
