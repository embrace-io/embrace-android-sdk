package io.embrace.android.embracesdk.testcases.session

import android.app.Activity
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.getStartTime
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.testframework.LifecycleTrackerMode
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule.Companion.DEFAULT_SDK_START_TIME_MS
import io.embrace.android.embracesdk.testframework.actions.SessionPartTimestamps
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController
import java.time.Duration

/**
 * Session boundaries produced by each [LifecycleTrackerMode].
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class ProcessLifecycleTrackerTest(
    private val lifecycleTrackerMode: LifecycleTrackerMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(
        otelSdkMode = OtelSdkMode.REGULAR,
        lifecycleTrackerMode = lifecycleTrackerMode,
    )

    @Test
    fun `background then foreground ends one session and starts another`() {
        lateinit var first: SessionPartTimestamps
        lateinit var second: SessionPartTimestamps
        testRule.runTest(
            testCaseAction = {
                first = recordSession(isBackgroundActivityEnabled = false)
                clock.tick(BACKGROUND_TIME_MS)
                second = recordSession()
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2)
                sessions[0].assertBounds(first.startTimeMs, first.endTimeMs)
                sessions[1].assertBounds(second.startTimeMs, second.endTimeMs)
            },
        )
    }

    @Test
    fun `cold start foregrounds at sdk start and the launch activity's stop backgrounds`() {
        assumeActivityTracker()
        var endTimeMs = 0L
        testRule.runTest(
            setupAction = {
                foregroundProcessAtStart = true
            },
            testCaseAction = {
                assertProcessState(ProcessState.Foreground)
                clock.tick(LAUNCH_DELAY_MS)
                val launch = Robolectric.buildActivity(Activity::class.java)
                runActivityStep { launch.create().start().resume() }
                clock.tick(SESSION_DURATION_MS)
                runActivityStep { launch.pause().stop() }
                endTimeMs = clock.now()
                runBackgroundDebounce()
            },
            assertAction = {
                getSingleSessionEnvelope().assertBounds(DEFAULT_SDK_START_TIME_MS, endTimeMs)
            },
        )
    }

    @Test
    fun `rotation inside the debounce stays in the foreground`() {
        assumeActivityTracker()
        var startTimeMs = 0L
        var endTimeMs = 0L
        testRule.runTest(
            testCaseAction = {
                val before = Robolectric.buildActivity(Activity::class.java)
                startTimeMs = clock.now()
                runActivityStep { before.create().start().resume() }
                clock.tick(SESSION_DURATION_MS)
                runActivityStep { before.pause().stop().destroy() }
                idleMainLooper(ROTATION_GAP_MS)
                assertProcessState(ProcessState.Foreground)

                val after = Robolectric.buildActivity(Activity::class.java)
                runActivityStep { after.create().start().resume() }
                clock.tick(SESSION_DURATION_MS)
                runActivityStep { after.pause().stop() }
                endTimeMs = clock.now()
                runBackgroundDebounce()
            },
            assertAction = {
                getSingleSessionEnvelope().assertBounds(startTimeMs, endTimeMs)
            },
        )
    }

    @Test
    fun `a gap longer than the debounce backgrounds between activities`() {
        assumeActivityTracker()
        val bounds = mutableListOf<Pair<Long, Long>>()
        testRule.runTest(
            testCaseAction = {
                repeat(2) {
                    val activity = Robolectric.buildActivity(Activity::class.java)
                    val startTimeMs = clock.now()
                    runActivityStep { activity.create().start().resume() }
                    clock.tick(SESSION_DURATION_MS)
                    runActivityStep { activity.pause().stop().destroy() }
                    bounds += startTimeMs to clock.now()
                    runBackgroundDebounce()
                    assertProcessState(ProcessState.Background)
                    clock.tick(ACTIVITY_GAP_MS)
                }
            },
            assertAction = {
                getSessionEnvelopes(2).zip(bounds).forEach { (session, bound) ->
                    session.assertBounds(bound.first, bound.second)
                }
            },
        )
    }

    @Test
    fun `a foreground process where no activity starts keeps the unknown-activity placeholder`() {
        assumeActivityTracker()
        testRule.runTest(
            setupAction = {
                foregroundProcessAtStart = true
            },
            testCaseAction = {
                clock.tick(SESSION_DURATION_MS)
                runBackgroundDebounce()
                assertProcessState(ProcessState.Foreground)
            },
        )
    }

    @Test
    fun `an activity whose start was never observed releases the unknown-activity placeholder when it stops`() {
        assumeActivityTracker()
        lateinit var launch: ActivityController<Activity>
        var endTimeMs = 0L
        testRule.runTest(
            setupAction = {
                foregroundProcessAtStart = true
                // started before the SDK registers for activity callbacks
                launch = Robolectric.buildActivity(Activity::class.java).create().start().resume()
            },
            testCaseAction = {
                clock.tick(SESSION_DURATION_MS)
                assertProcessState(ProcessState.Foreground)
                runActivityStep { launch.pause().stop() }
                endTimeMs = clock.now()
                runBackgroundDebounce()
            },
            assertAction = {
                getSingleSessionEnvelope().assertBounds(DEFAULT_SDK_START_TIME_MS, endTimeMs)
                assertProcessState(ProcessState.Background)
            },
        )
    }

    private fun assumeActivityTracker() = assumeTrue(lifecycleTrackerMode == LifecycleTrackerMode.ACTIVITY)

    private fun runActivityStep(step: () -> Unit) {
        step()
        testRule.setup.shadowMainLooper.idle()
    }

    private fun idleMainLooper(durationMs: Long) {
        testRule.setup.shadowMainLooper.idleFor(Duration.ofMillis(durationMs))
    }

    private fun runBackgroundDebounce() = testRule.setup.runBackgroundDebounce()

    private fun assertProcessState(expected: ProcessState) =
        assertEquals(expected, testRule.services.lifecycleTracker.getProcessState())

    private fun Envelope<SessionPartPayload>.assertBounds(startTimeMs: Long, endTimeMs: Long) {
        assertEquals(startTimeMs, getStartTime())
        assertEquals(endTimeMs, findSessionPartSpan().endTimeNanos?.nanosToMillis())
    }

    companion object {
        private const val SESSION_DURATION_MS = 30_000L
        private const val BACKGROUND_TIME_MS = 60_000L

        private const val LAUNCH_DELAY_MS = 500L
        private const val ACTIVITY_GAP_MS = 5_000L

        /** Shorter than the tracker's background debounce. */
        private const val ROTATION_GAP_MS = 300L

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = LifecycleTrackerMode.entries.map { arrayOf(it) }
    }
}
