@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.session

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.config.resolved.AutoDataCaptureConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.session.lifecycle.ActivityProcessLifecycleTracker
import io.embrace.android.embracesdk.internal.session.lifecycle.AndroidxProcessLifecycleTracker
import io.embrace.android.embracesdk.internal.session.lifecycle.ProcessLifecycleMonitor
import io.embrace.android.embracesdk.internal.session.lifecycle.createLifecycleTracker
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the config gate that decides which [io.embrace.android.embracesdk.internal.session.lifecycle.LifecycleTracker]
 * implementation is used.
 */
internal class LifecycleTrackerFactoryTest {

    @Test
    fun `activity implementation used by default`() {
        val tracker = createTracker(activityTrackerEnabled = null)
        assertTrue(tracker is ActivityProcessLifecycleTracker)
    }

    @Test
    fun `androidx implementation used when activity implementation disabled by config`() {
        val tracker = createTracker(activityTrackerEnabled = false)
        assertTrue(tracker is AndroidxProcessLifecycleTracker)
    }

    private fun createTracker(activityTrackerEnabled: Boolean?) = createLifecycleTracker(
        configService = FakeConfigService(
            config = EmbraceConfig(
                autoDataCapture = {
                    AutoDataCaptureConfig(activityProcessLifecycleTrackerEnabled = { activityTrackerEnabled })
                },
            ),
        ),
        errorHandler = FakeErrorHandler(),
        processLifecycleMonitor = { ProcessLifecycleMonitor() },
    )
}
