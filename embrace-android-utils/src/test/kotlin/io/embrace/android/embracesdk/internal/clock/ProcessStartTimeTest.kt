package io.embrace.android.embracesdk.internal.clock

import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.util.ReflectionHelpers

@RunWith(AndroidJUnit4::class)
internal class ProcessStartTimeTest {

    private val clock = FakeClock(currentTime = SDK_CLOCK_NOW_MS)
    private val sdkStartTimeMs = SDK_CLOCK_NOW_MS - 10
    private var originalStartElapsedRealtime = 0L

    @Before
    fun setUp() {
        originalStartElapsedRealtime = Process.getStartElapsedRealtime()
    }

    @After
    fun tearDown() {
        setProcessStart(originalStartElapsedRealtime)
    }

    @Test
    fun `the platform's figure is translated from time since boot to the sdk's clock`() {
        setProcessStart(SystemClock.elapsedRealtime() - 40)

        assertEquals(SDK_CLOCK_NOW_MS - 40, startTimeOn(Build.VERSION_CODES.N))
    }

    @Test
    fun `a platform figure after the sdk's own start is replaced by the sdk's start`() {
        setProcessStart(SystemClock.elapsedRealtime() + 5_000)

        assertEquals(sdkStartTimeMs, startTimeOn(Build.VERSION_CODES.N))
    }

    @Test
    fun `an android version with no such figure falls back to the sdk's start`() {
        setProcessStart(SystemClock.elapsedRealtime() - 40)

        assertEquals(sdkStartTimeMs, startTimeOn(Build.VERSION_CODES.M))
    }

    private fun startTimeOn(sdkInt: Int): Long =
        ProcessStartTime(clock, VersionChecker { min -> sdkInt >= min }).millis(sdkStartTimeMs)

    private fun setProcessStart(elapsedRealtimeMs: Long) {
        ReflectionHelpers.setStaticField(Process::class.java, "sStartElapsedRealtime", elapsedRealtimeMs)
    }

    private companion object {
        const val SDK_CLOCK_NOW_MS = 1_700_000_000_000L
    }
}
