package io.embrace.android.embracesdk.internal.state

import android.os.Build
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.internal.clock.TimeSource
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
internal class ProcessStartTimeTest {

    private lateinit var clock: FakeClock

    @Before
    fun setUp() {
        clock = FakeClock(NOW_MS)
    }

    @Test
    fun `platform process start is converted to sdk clock time`() {
        val startTime = processStartTime(apiLevel = Build.VERSION_CODES.N)

        // the process is as old on the SDK's clock as the platform says it is on its own
        val ageMs = ELAPSED_NOW_MS - Process.getStartElapsedRealtime()
        assertEquals(NOW_MS - ageMs, startTime.onSdkClock(sdkStartTimeMs = NOW_MS))
    }

    @Test
    fun `result is clamped to the sdk start time`() {
        val startTime = processStartTime(apiLevel = Build.VERSION_CODES.N)
        val sdkStartTimeMs = NOW_MS - ELAPSED_NOW_MS - 1

        assertEquals(sdkStartTimeMs, startTime.onSdkClock(sdkStartTimeMs))
    }

    @Test
    fun `older api levels fall back to the sdk start time`() {
        val startTime = processStartTime(apiLevel = Build.VERSION_CODES.M)

        assertEquals(SDK_START_MS, startTime.onSdkClock(SDK_START_MS))
    }

    private fun processStartTime(apiLevel: Int) = ProcessStartTime(
        clock = clock,
        versionChecker = VersionChecker { min -> apiLevel >= min },
        elapsedRealtime = TimeSource { ELAPSED_NOW_MS },
    )

    private companion object {
        const val NOW_MS = 1_700_000_000_000L
        const val SDK_START_MS = NOW_MS - 5_000L

        // later than any figure the test's platform gives for the start of its process
        const val ELAPSED_NOW_MS = 100_000_000L
    }
}
