package io.embrace.android.embracesdk.internal.state

import android.os.Build
import android.os.Process
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.clock.TimeSource
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import kotlin.math.min

/**
 * When this process started, as a time on the SDK's own clock: the earliest time a state can have changed at.
 *
 * The platform says when the process started as a reading of [elapsedRealtime], which is also what the SDK's clock
 * follows, so the process's age is the same on both.
 */
class ProcessStartTime(
    private val clock: Clock,
    private val versionChecker: VersionChecker,
    private val elapsedRealtime: TimeSource,
) {

    /**
     * [sdkStartTimeMs] is when the SDK started, on the SDK's clock. The process cannot have started after the SDK did,
     * so that is the answer wherever the platform's figure says otherwise, and where the platform has none.
     */
    fun onSdkClock(sdkStartTimeMs: Long): Long {
        if (!versionChecker.isAtLeast(Build.VERSION_CODES.N)) {
            return sdkStartTimeMs
        }
        val processAgeMs = elapsedRealtime.read() - Process.getStartElapsedRealtime()
        return min(clock.now() - processAgeMs, sdkStartTimeMs)
    }
}
