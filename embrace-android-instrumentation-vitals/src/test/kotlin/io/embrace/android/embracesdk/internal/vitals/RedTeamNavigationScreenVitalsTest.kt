package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.semconv.EmbScreenVitalsAttributes
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Red-team reproduction of F21, at the events NavControllerTracker emits: a navigation screen starts with its destination and
 * stays open while its Activity pauses (the tracker only stops it on a destination change or Activity destruction), so the
 * Activity that opens over it is rendered inside its totals.
 */
internal class RedTeamNavigationScreenVitalsTest {

    private val eventBus = EventBus(FakeErrorHandler())
    private val collector = VitalsCollector(eventBus).apply { subscribe() }

    @Suppress("unused")
    private val writer = ScreenVitalsWriter(eventBus, collector).apply { subscribe() }

    private val homeTag = Any()
    private val settingsTag = Any()

    @Test
    fun `F21 a navigation screen's totals do not include frames another Activity rendered while it was paused`() {
        // MainActivity shows the navigation destination 'home' and renders one clean frame
        eventBus.emit(ScreenStart.KEY, ScreenStart("home", ScreenSource.Navigation, MAIN_ACTIVITY, 0L, screenTag = homeTag))
        collector.onFrame(vsyncNanos = 0L, frameDispatchNanos = 0L, jankNanos = 0L, stuckNanos = 0L, expectedFrames = 1)

        // SettingsActivity opens over it: MainActivity's own Activity screen stops, and 'home' stays open
        eventBus.emit(ScreenStart.KEY, ScreenStart("SettingsActivity", ScreenSource.Activity, SETTINGS_ACTIVITY, 1L, screenTag = settingsTag))
        repeat(3) {
            collector.onFrame(vsyncNanos = 0L, frameDispatchNanos = 0L, jankNanos = 10 * NANOS_PER_FRAME, stuckNanos = 0L, expectedFrames = 11)
        }
        stop("SettingsActivity", ScreenSource.Activity, SETTINGS_ACTIVITY, settingsTag)

        // the user returns to MainActivity and navigates away from 'home'
        val home = stop("home", ScreenSource.Navigation, MAIN_ACTIVITY, homeTag)
        assertEquals(
            "home rendered one clean frame, the dropped frames are SettingsActivity's",
            null,
            home[EmbScreenVitalsAttributes.SMOOTHNESS_DROPPED_FRAMES],
        )
    }

    private fun stop(name: String, source: ScreenSource, screenId: Int, tag: Any): Map<String, String> {
        val stop = ScreenStop(source, screenId, timestampMs = 2L, ScreenStop.Reason.Navigated, screenTag = tag)
        eventBus.emit(ScreenStop.KEY, stop)
        return stop.writtenAttributes().also { println("screen_stop $name: $it") }
    }

    private companion object {
        const val MAIN_ACTIVITY = 1
        const val SETTINGS_ACTIVITY = 2
        const val NANOS_PER_FRAME = 16_666_667L
    }
}
