package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.LifecycleTrackerMode
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * ThreadBlockageFeatureTest checks each sample event a delivered thread-blockage span holds, but never how many
 * it holds. This counts them, for a blockage sampled fewer times than the default limit of 80 stacktraces.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class RedTeamThreadBlockageSampleCountTest(
    otelSdkMode: OtelSdkMode,
) {

    private lateinit var watchdogExecutor: BlockingScheduledExecutorService

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(
        otelSdkMode,
        lifecycleTrackerMode = LifecycleTrackerMode.ANDROIDX,
    ) {
        EmbraceSetupInterface(
            workersToFake = listOf(Worker.Background.ThreadBlockageWatchdogWorker),
            threadBlockageWatchdogThread = Thread.currentThread(),
        ).also {
            with(it) {
                watchdogExecutor = getFakedWorkerExecutor(Worker.Background.ThreadBlockageWatchdogWorker)
                watchdogExecutor.blockingMode = true
            }
        }
    }

    @Test
    fun `a delivered thread blockage holds every sample taken during it`() {
        val sampleCount = 20

        testRule.runTest(
            testCaseAction = {
                recordSession {
                    triggerThreadBlockage(sampleCount)
                }
            },
            assertAction = {
                val span = checkNotNull(getSingleSessionEnvelope().data.spans).single { it.name == SPAN_NAME }
                assertEquals(sampleCount, span.events?.size)
            },
        )
    }

    /**
     * The same steps as ThreadBlockageFeatureTest.triggerThreadBlockage, for a blockage that ends.
     */
    private fun triggerThreadBlockage(sampleCount: Int) {
        testRule.services.threadBlockageService?.simulateTargetThreadResponse()
        with(watchdogExecutor) {
            blockingMode = true
            moveForwardAndRunBlocked(0)
            moveForwardAndRunBlocked(THREAD_BLOCKAGE_THRESHOLD_MS)
            repeat(sampleCount) {
                moveForwardAndRunBlocked(INTERVAL_MS)
            }
            testRule.services.threadBlockageService?.simulateTargetThreadResponse()
            blockingMode = false
            runCurrentlyBlocked()
        }
    }

    internal companion object {
        private const val INTERVAL_MS = 100L
        private const val THREAD_BLOCKAGE_THRESHOLD_MS = 1000L
        private const val SPAN_NAME = "emb-thread-blockage"

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
