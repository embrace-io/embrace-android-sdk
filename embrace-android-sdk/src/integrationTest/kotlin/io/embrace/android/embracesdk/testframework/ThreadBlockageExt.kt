package io.embrace.android.embracesdk.testframework

import io.embrace.android.embracesdk.internal.worker.Worker

private const val BLOCKAGE_THRESHOLD_MS = 1000L
private const val SAMPLE_INTERVAL_MS = 100L

/**
 * Blocks the main thread for the detection threshold, then for long enough to take [samples]. The watchdog worker must be faked.
 */
internal fun SdkIntegrationTestRule.blockMainThread(samples: Int) {
    services.threadBlockageService?.simulateTargetThreadResponse()
    with(setup.getFakedWorkerExecutor(Worker.Background.ThreadBlockageWatchdogWorker)) {
        moveForwardAndRunBlocked(0)
        moveForwardAndRunBlocked(BLOCKAGE_THRESHOLD_MS)
        repeat(samples) { moveForwardAndRunBlocked(SAMPLE_INTERVAL_MS) }
    }
}
