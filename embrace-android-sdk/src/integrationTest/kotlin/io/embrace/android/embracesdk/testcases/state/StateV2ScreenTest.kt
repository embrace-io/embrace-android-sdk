package io.embrace.android.embracesdk.testcases.state

import android.app.Activity
import android.os.Build
import android.view.FrameMetrics
import io.embrace.android.embracesdk.semconv.EmbFrameCountsAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.FrameMetricsBuilder

/**
 * The current screen under the newer state model, where the frames rendered on a screen go with the change that leaves it.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateV2ScreenTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(workersToFake = STATE_V2_WORKERS, simulatedSdkInt = Build.VERSION_CODES.R).apply {
            STATE_V2_WORKERS.forEach { getFakedWorkerExecutor(it).blockingMode = false }
        }
    }

    @Test
    fun `a screen transition lists the frame counts gathered on the outgoing screen`() {
        val activities = listOf(
            Robolectric.buildActivity(HomeActivity::class.java),
            Robolectric.buildActivity(SettingsActivity::class.java),
        )
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig().copy(
                pctNavigationStateCaptureEnabled = 100.0f,
                pctSmoothnessEnabled = 100.0f,
            ),
            testCaseAction = {
                simulateOpeningActivities(
                    addStartupActivity = false,
                    startInBackground = true,
                    activitiesAndActions = listOf(
                        // at 60 frames a second the 45ms frame takes three frames' time, so two are dropped of five
                        activities[0] to { activities[0].get().renderFrames(5, 5, 45) },
                        // none dropped of one
                        activities[1] to { activities[1].get().renderFrames(5) },
                    ),
                )
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val screens = checkNotNull(changeLog.events).filter { it.stateName() == "screen-automatic" }
                val counts = screens.map { event ->
                    event.attr(EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES) to
                        event.attr(EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES)
                }

                // the change to the first screen leaves a placeholder, on which nothing was rendered
                assertEquals(listOf(null to null, "2" to "5", "0" to "1"), counts)

                // and those two keys are all a change of the screen carries beside the SDK's own
                screens.forEach { event ->
                    val own = event.attributes.orEmpty().mapNotNull { it.key }.filterNot { it.startsWith("emb.app.state.") }
                    assertTrue(
                        own.toString(),
                        own.all {
                            it == EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES ||
                                it == EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES
                        },
                    )
                }
            },
        )
    }

    /**
     * Hands the Activity's frame listeners one frame for each entry, each taking that many milliseconds to draw.
     */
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
}
