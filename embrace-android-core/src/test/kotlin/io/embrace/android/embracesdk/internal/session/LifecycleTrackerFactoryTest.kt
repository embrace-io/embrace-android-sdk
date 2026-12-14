@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.session

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.config.resolved.AutoDataCaptureConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.session.lifecycle.ActivityProcessLifecycleTracker
import io.embrace.android.embracesdk.internal.session.lifecycle.AndroidxProcessLifecycleTracker
import io.embrace.android.embracesdk.internal.session.lifecycle.createLifecycleTracker
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the config gate that decides which [io.embrace.android.embracesdk.internal.session.lifecycle.LifecycleTracker]
 * implementation is used.
 */
internal class LifecycleTrackerFactoryTest {

    private var importanceReads = 0

    @Test
    fun `activity implementation used by default`() {
        val tracker = createTracker(activityTrackerEnabled = null)
        assertTrue(tracker is ActivityProcessLifecycleTracker)
        assertEquals(1, importanceReads)
    }

    @Test
    fun `androidx implementation used when activity implementation disabled by config`() {
        val tracker = createTracker(activityTrackerEnabled = false)
        assertTrue(tracker is AndroidxProcessLifecycleTracker)
        assertEquals(0, importanceReads)
    }

    private fun createTracker(activityTrackerEnabled: Boolean?) = createLifecycleTracker(
        configService = FakeConfigService(
            config = EmbraceConfig(
                autoDataCapture = {
                    AutoDataCaptureConfig(activityProcessLifecycleTrackerEnabled = { activityTrackerEnabled })
                },
            ),
        ),
        eventBus = EventBus(FakeErrorHandler()),
        initialImportance = {
            importanceReads++
            null
        },
        errorHandler = FakeErrorHandler(),
        importanceExecutor = { it.run() },
    )
}
