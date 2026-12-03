package io.embrace.android.embracesdk.testcases.features

import android.app.Activity
import android.os.Build
import android.view.FrameMetrics
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpanOfType
import io.embrace.android.embracesdk.assertions.getNavigationStateSpan
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.semconv.EmbFrameCountsAttributes
import io.embrace.android.embracesdk.semconv.EmbScreenVitalsAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.FrameMetricsBuilder

/**
 * Frames rendered on each screen are counted by the vitals instrumentation and recorded on the navigation transition that leaves the
 * screen and on the screen's `screen_stop` event, and in total on the foreground session part.
 *
 * The jank budget is the 60Hz refresh interval (16.67ms) times the default 2x multiplier.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class FrameCountsFeatureTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode) {
        EmbraceSetupInterface(simulatedSdkInt = Build.VERSION_CODES.R)
    }

    private val remoteConfig = RemoteConfig(
        pctNavigationStateCaptureEnabled = 100.0f,
        pctSmoothnessEnabled = 100.0f,
    )

    @Test
    fun `frame counts are recorded per screen on navigation transitions and screen stops, and per foreground session part`() {
        val activities = listOf(
            Robolectric.buildActivity(HomeActivity::class.java),
            Robolectric.buildActivity(SettingsActivity::class.java),
            Robolectric.buildActivity(ProfileActivity::class.java),
        )
        testRule.runTest(
            persistedRemoteConfig = remoteConfig,
            testCaseAction = {
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    activitiesAndActions = listOf(
                        // the 45ms frame spans ceil(45 / 16.67) = 3 vsyncs, 2 dropped; expected 1 + 1 + 3 = 5
                        activities[0] to { activities[0].get().renderFrames(5, 5, 45) },
                        // 0 dropped; expected 1
                        activities[1] to { activities[1].get().renderFrames(5) },
                        // the 60ms frame spans ceil(60 / 16.67) = 4 vsyncs, 3 dropped; expected 4
                        activities[2] to { activities[2].get().renderFrames(60) },
                    ),
                )
            },
            assertAction = {
                val session = getSessionEnvelopes(1).single()
                val transitions = checkNotNull(checkNotNull(session.getNavigationStateSpan()).events)
                assertEquals(4, transitions.size)

                // leaving the Initializing system state records nothing
                assertNull(transitions[0].attributes?.findAttributeValue(EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES))
                transitions[1].assertFrameCounts(dropped = 2, expected = 5) // leaving Home
                transitions[2].assertFrameCounts(dropped = 0, expected = 1) // leaving Settings
                transitions[3].assertFrameCounts(dropped = 3, expected = 4) // leaving Profile, to Backgrounded

                // each Activity's screen_stop carries the same counts, a zero count left off
                val screenStops = checkNotNull(session.findSpanOfType(EmbType.Ux.Screen).events).filter { it.name == "screen_stop" }
                assertEquals(3, screenStops.size)
                screenStops[0].assertScreenFrameCounts(dropped = "2", expected = "5") // Home
                screenStops[1].assertScreenFrameCounts(dropped = null, expected = "1") // Settings
                screenStops[2].assertScreenFrameCounts(dropped = "3", expected = "4") // Profile

                val sessionAttrs = checkNotNull(session.findSessionPartSpan().attributes)
                assertEquals("5", sessionAttrs.findAttributeValue(EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES))
                assertEquals("10", sessionAttrs.findAttributeValue(EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES))
            },
            otelExportAssertion = {
                val sessionAttrs = awaitSpans(1) { span ->
                    span.name == "emb-session" &&
                        span.attributes.asMap().keys.any { it.key == EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES }
                }.single().attributes.asMap().mapKeys { it.key.key }
                assertEquals(5L, sessionAttrs[EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES])
                assertEquals(10L, sessionAttrs[EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES])
            },
        )
    }

    private fun SpanEvent.assertFrameCounts(dropped: Int, expected: Int) {
        val attrs = checkNotNull(attributes)
        assertEquals(dropped.toString(), attrs.findAttributeValue(EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES))
        assertEquals(expected.toString(), attrs.findAttributeValue(EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES))
    }

    private fun SpanEvent.assertScreenFrameCounts(dropped: String?, expected: String) {
        val attrs = checkNotNull(attributes)
        assertEquals(dropped, attrs.findAttributeValue(EmbScreenVitalsAttributes.SMOOTHNESS_DROPPED_FRAMES))
        assertEquals(expected, attrs.findAttributeValue(EmbScreenVitalsAttributes.SMOOTHNESS_EXPECTED_FRAMES))
    }

    /** Delivers one frame per entry to the Activity's frame-metrics listeners, each taking that many milliseconds to render. */
    private fun Activity.renderFrames(vararg durationsMs: Long) {
        durationsMs.forEach { durationMs ->
            val frame = FrameMetricsBuilder()
                .setMetric(FrameMetrics.DRAW_DURATION, durationMs * 1_000_000L)
                .build()
            shadowOf(window).reportOnFrameMetricsAvailable(frame)
        }
    }

    class HomeActivity : Activity()
    class SettingsActivity : Activity()
    class ProfileActivity : Activity()

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
