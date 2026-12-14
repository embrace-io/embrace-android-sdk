package io.embrace.android.embracesdk.internal.vitals.screenload

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.internal.vitals.fake.FakeVitalsScheduler
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Reproduces a missed defect: negative `screen_load_timeout_ms` from remote config reaches
 * `ScreenLoadTracker.scheduleTimeout()` unchecked and throws `IllegalArgumentException` in
 * `coerceIn(0L, timeoutMs)`.
 *
 * Belongs at:
 * embrace-android-instrumentation-vitals/src/test/kotlin/io/embrace/android/embracesdk/internal/vitals/screenload/RedTeamScreenLoadTimeoutTest.kt
 */
@RunWith(AndroidJUnit4::class)
internal class RedTeamScreenLoadTimeoutTest {

    @Test
    fun `a negative screen load timeout does not throw on navigation start`() {
        val scheduler = FakeVitalsScheduler()
        val tracker = ScreenLoadTracker(
            scheduler = scheduler,
            clock = { 0L },
            emit = {},
            timeoutMs = -1L,
        )
        tracker.onNavigationStart(screenName = "DetailActivity")
    }
}
