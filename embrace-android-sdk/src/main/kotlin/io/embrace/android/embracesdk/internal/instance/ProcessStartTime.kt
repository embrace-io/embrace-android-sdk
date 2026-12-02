package io.embrace.android.embracesdk.internal.instance

import android.os.Build
import android.os.Process
import android.os.SystemClock
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.utils.VersionChecker

/**
 * When the process started, as a [clock] timestamp. [Process.getStartElapsedRealtime] exists from API 24 only, so below that
 * the SDK's own start is the best there is.
 */
internal class ProcessStartTime(
    private val clock: Clock,
    private val versionChecker: VersionChecker,
) {

    /**
     * Never later than [sdkStartTimeMs], which is when the SDK started, and a process starts before that.
     */
    fun cappedAt(sdkStartTimeMs: Long): Long {
        if (!versionChecker.isAtLeast(Build.VERSION_CODES.N)) {
            return sdkStartTimeMs
        }
        val sinceProcessStartMs = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()
        return minOf(sdkStartTimeMs, clock.now() - sinceProcessStartMs)
    }
}
