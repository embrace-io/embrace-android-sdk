package io.embrace.android.embracesdk.instrumentation.leaks

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Red-team cases for I5, survival since the last report (#5100, #5101). Belongs beside `LeakDetectorTest`.
 *
 * These call `suspects(baseCycleCount, cycleCount)`, which 9.5.0 does not have: there, the first test's last assertion is
 * `assertEquals(1, detector.suspects().size)`, `trackOpened` and `trackClosed` take no owner, and the second test has no
 * equivalent, as 9.5.0 reported every suspect in every part.
 */
internal class RedTeamLeakDetectorTest {

    /**
     * `Debug.getRuntimeStat("art.gc.gc-count")` returns null where the runtime does not expose the stat, and
     * `currentGcCycleCount` then stays at 0. A suspect is still confirmed (by its sentinels), so it is still reported.
     */
    @Test
    fun `a confirmed suspect is reported when the runtime gives no GC count`() {
        val detector = LeakDetector(clock = { 1000L }, errorHandler = FakeErrorHandler(), gcCycleCountReader = { null })
        val leaked = Any()
        detector.trackOpened(leaked, TrackingSource.ACTIVITY)
        val ref = checkNotNull(detector.trackClosed(leaked, TrackingSource.ACTIVITY, "token"))
        val confirmation = checkNotNull(detector.onSentinelReclaimed(ref))
        assertNull(detector.onSentinelReclaimed(confirmation))
        assertEquals("it is tracked as a confirmed suspect", 1, detector.confirmedSuspects().size)

        // what LeakDetectionDataSource.onPreSessionEnd passes on its first report
        val cycleCount = detector.currentGcCycleCount()
        assertEquals("the suspect is in the report", 1, detector.suspects(0L, cycleCount).size)
        assertNotNull(leaked)
    }

    /**
     * A collection reclaims a suspect's confirmation sentinel. A session part ends, and reports at that collection's count, before
     * the detector thread has dequeued the sentinel. The suspect is then confirmed at the count the report already used as its
     * baseline. `encodeLeakCandidates`: "Each suspect is new in exactly one report, so its close time is sent once";
     * `LeakDetector.suspects`: "one confirmed since the previous report counts from one before it, so that cycle is represented too".
     */
    @Test
    fun `a suspect confirmed by the collection the previous report counted is new in the next report`() {
        var gcCycleCount = 5L
        val detector = LeakDetector(
            clock = { 1000L },
            errorHandler = FakeErrorHandler(),
            gcCycleCountReader = { gcCycleCount.toString() },
        )
        val leaked = Any()
        detector.trackOpened(leaked, TrackingSource.ACTIVITY)
        val ref = checkNotNull(detector.trackClosed(leaked, TrackingSource.ACTIVITY, "token"))
        val confirmation = checkNotNull(detector.onSentinelReclaimed(ref))

        // collection 6 reclaims the confirmation sentinel, and a part ends before the detector thread dequeues it
        gcCycleCount = 6L
        assertTrue("not confirmed yet, so not in this report", detector.suspects(0L, 6L).isEmpty())
        assertNull(detector.onSentinelReclaimed(confirmation))

        gcCycleCount = 9L
        val reported = detector.suspects(6L, 9L).single()
        assertTrue("its close time is sent in this report, the first that includes it", reported.isNew)
        assertEquals("collection 6, which confirmed it, and the three since", 4L, reported.cyclesSurvived)
        assertNotNull(leaked)
    }
}
