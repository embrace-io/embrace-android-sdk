package io.embrace.android.embracesdk.internal.clock

import android.os.Build
import android.os.Process
import android.os.SystemClock
import io.embrace.android.embracesdk.internal.utils.VersionChecker

/**
 * Finds when the current process started, on the SDK's clock.
 */
class ProcessStartTime(
    private val clock: Clock,
    private val versionChecker: VersionChecker,
) {

    /**
     * The process's start time as the platform reports it, where it gives one, and otherwise [sdkStartTimeMs],
     * the SDK's own start time, which the answer is never later than.
     */
    fun millis(sdkStartTimeMs: Long): Long {
        if (!versionChecker.isAtLeast(Build.VERSION_CODES.N)) {
            return sdkStartTimeMs
        }
        // the platform counts from boot, so the boot is placed on the SDK's clock first
        val bootTimeMs = clock.now() - SystemClock.elapsedRealtime()
        return minOf(sdkStartTimeMs, bootTimeMs + Process.getStartElapsedRealtime())
    }
}
