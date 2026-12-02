package io.embrace.android.embracesdk.internal.instance

import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.internal.utils.VersionChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(AndroidJUnit4::class)
internal class ProcessStartTimeTest {

    private val clock = FakeClock(NOW_MS)

    @Test
    fun `the SDK's start time is used where the platform cannot say when the process started`() {
        assertEquals(SDK_START_MS, ProcessStartTime(clock, VersionChecker { false }).cappedAt(SDK_START_MS))
    }

    @Test
    fun `the platform's time since process start is counted back from now on the SDK's clock`() {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        val sinceProcessStartMs = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()
        assertTrue(sinceProcessStartMs >= 3_000)

        // the SDK started just now, so the process start is the earlier of the two
        assertEquals(NOW_MS - sinceProcessStartMs, ProcessStartTime(clock, VersionChecker { true }).cappedAt(NOW_MS))
    }

    @Test
    fun `the process start is never later than the SDK's start`() {
        assertEquals(EARLY_SDK_START_MS, ProcessStartTime(clock, VersionChecker { true }).cappedAt(EARLY_SDK_START_MS))
    }

    private companion object {
        const val NOW_MS = 1_700_000_000_000L
        const val SDK_START_MS = NOW_MS - 250
        const val EARLY_SDK_START_MS = 1_000L
    }
}
