package io.embrace.android.embracesdk.testcases.persistence

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.PersistenceMode
import io.embrace.android.embracesdk.internal.config.behavior.DEFAULT_PERIODIC_CACHE_INTERVAL_MS
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.LifecycleTrackerMode
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * A foreground session part whose process dies (as when the system kills an app that is not responding) is
 * delivered by the next launch. These tests check that the thread blockages the dead process detected in that
 * part are in what the next launch delivers, under both persistence modes.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class RedTeamThreadBlockageDeadPartTest(
    private val persistenceMode: PersistenceMode,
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
            workersToFake = listOf(
                Worker.Background.ThreadBlockageWatchdogWorker,
                Worker.Background.PersistenceWorker,
                Worker.Background.PeriodicCacheWorker,
                Worker.Background.NonIoRegWorker,
                Worker.Background.IoRegWorker,
            ),
            threadBlockageWatchdogThread = Thread.currentThread(),
        ).apply {
            watchdogExecutor = getFakedWorkerExecutor(Worker.Background.ThreadBlockageWatchdogWorker)
            watchdogExecutor.blockingMode = true
            getFakedWorkerExecutor(Worker.Background.PersistenceWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.IoRegWorker).blockingMode = false
        }
    }

    @Test
    fun `a thread blockage that completed before the process died is delivered by the next launch`() {
        killActiveSessionPart {
            triggerThreadBlockage(sampleCount = 5, incomplete = false)
            persistAfterOneInterval()
            persistAfterOneInterval()
        }
        relaunch {
            assertEquals(1, deliveredThreadBlockageCount())
        }
    }

    @Test
    fun `a thread blockage in progress when the process died is delivered by the next launch`() {
        killActiveSessionPart {
            triggerThreadBlockage(sampleCount = 5, incomplete = true)
            persistAfterOneInterval()
            persistAfterOneInterval()
        }
        relaunch {
            assertEquals(1, deliveredThreadBlockageCount())
        }
    }

    private fun EmbracePayloadAssertionInterface.deliveredThreadBlockageCount(): Int =
        getSessionEnvelopes(1).single().data.spans.orEmpty().count { it.name == SPAN_NAME }

    private fun killActiveSessionPart(action: EmbraceActionInterface.() -> Unit) {
        testRule.runTest(
            persistedRemoteConfig = remoteConfig(),
            testCaseAction = {
                recordSession(endInBackground = false) {
                    persistDueWrites()
                    action()
                }
                killProcess()
            },
            assertAction = {
                assertEquals(0, getSessionEnvelopes(0).size)
            },
        )
    }

    private fun relaunch(assertAction: EmbracePayloadAssertionInterface.() -> Unit) {
        testRule.services.networkConnectivityService.close()
        testRule.services.otelSdkConfig.close()
        testRule.services.workerThreadPool.close()
        testRule.runTest(
            persistedRemoteConfig = remoteConfig(),
            testCaseAction = {},
            assertAction = assertAction,
        )
    }

    /**
     * The same steps as ThreadBlockageFeatureTest: the main thread stops answering the heartbeat, the watchdog
     * marks it blocked and samples it, and unless [incomplete] it answers again.
     */
    private fun triggerThreadBlockage(sampleCount: Int, incomplete: Boolean) {
        testRule.services.threadBlockageService?.simulateTargetThreadResponse()
        with(watchdogExecutor) {
            blockingMode = true
            moveForwardAndRunBlocked(0)
            moveForwardAndRunBlocked(THREAD_BLOCKAGE_THRESHOLD_MS)
            repeat(sampleCount) {
                moveForwardAndRunBlocked(INTERVAL_MS)
            }
            if (!incomplete) {
                testRule.services.threadBlockageService?.simulateTargetThreadResponse()
            }
            blockingMode = false
            runCurrentlyBlocked()
        }
    }

    /**
     * Lets one write interval pass and runs the writes due by then: the multi-file mode's debounced writes and
     * the single-file mode's periodic cache tick.
     */
    private fun EmbraceActionInterface.persistAfterOneInterval() {
        clock.tick(WRITE_INTERVAL_MS)
        persistDueWrites()
    }

    private fun persistDueWrites() {
        persistenceWorkers.forEach { worker ->
            testRule.setup.getFakedWorkerExecutor(worker).runCurrentlyBlocked()
        }
    }

    /**
     * Kills the process: every write still waiting on a debounce or a cache tick dies with it.
     */
    private fun killProcess() {
        persistenceWorkers.forEach { worker ->
            testRule.setup.getFakedWorkerExecutor(worker).apply {
                blockingMode = true
                shutdownNow()
            }
        }
        testRule.services.intakeService.shutdown()
    }

    private fun remoteConfig() = RemoteConfig(
        pctMultiFilePersistenceEnabled = persistenceMode.pctEnabled,
        backgroundActivityConfig = BackgroundActivityRemoteConfig(100f),
    )

    internal companion object {
        private const val WRITE_INTERVAL_MS = DEFAULT_PERIODIC_CACHE_INTERVAL_MS
        private const val INTERVAL_MS = 100L
        private const val THREAD_BLOCKAGE_THRESHOLD_MS = 1000L
        private const val SPAN_NAME = "emb-thread-blockage"

        private val persistenceWorkers = listOf(
            Worker.Background.PersistenceWorker,
            Worker.Background.PeriodicCacheWorker,
        )

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-{1}")
        fun modes(): List<Array<Any>> = PersistenceMode.parameters(OtelSdkMode.entries)
    }
}
