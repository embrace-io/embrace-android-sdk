package io.embrace.android.embracesdk.instrumentation.leaks

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Red-team reproduction, expected to FAIL at 618d0b782.
 *
 * Belongs at: embrace-android-instrumentation-leaks/src/test/kotlin/io/embrace/android/embracesdk/instrumentation/leaks/
 * Run with:   copy into the module, then ./gradlew verify --continue (the only Gradle run the repository's AGENTS.md allows)
 */
internal class RedTeamLeakDetectorTest {

    /**
     * encodeLeakCandidates' doc: "Each suspect is new in exactly one report, so its close time is sent once."
     *
     * A session part ends (LeakDetectionDataSource.onPreSessionEnd reads the GC count) after the collection that confirms a suspect
     * has been counted, but before the detector thread has handled the reclaimed sentinel. The suspect is then confirmed at the same
     * GC count the report used as its baseline, and no later report ever marks it new.
     */
    @Test
    fun `F32 a suspect confirmed at the GC count of the previous report is new in the next one`() {
        var gcCycleCount = 9L
        val detector = LeakDetector(
            clock = { 1000L },
            errorHandler = FakeErrorHandler(),
            gcCycleCountReader = { gcCycleCount.toString() },
        )
        val leaked = Any()
        detector.trackOpened(leaked, TrackingSource.ACTIVITY)
        val ref = checkNotNull(detector.trackClosed(leaked, TrackingSource.ACTIVITY, "token"))
        val confirmation = checkNotNull(detector.onSentinelReclaimed(ref))

        // collection 10 reclaims the confirming sentinel; the session part ends before the detector thread handles it
        gcCycleCount = 10L
        assertTrue("not yet confirmed at the report", detector.suspects(0L, 10L).isEmpty())
        detector.onSentinelReclaimed(confirmation)

        // the next report, two collections later
        gcCycleCount = 12L
        val reported = detector.suspects(10L, 12L).single()
        assertTrue("first report it appears in marks it new, so its close time is sent", reported.isNew)
    }
}
