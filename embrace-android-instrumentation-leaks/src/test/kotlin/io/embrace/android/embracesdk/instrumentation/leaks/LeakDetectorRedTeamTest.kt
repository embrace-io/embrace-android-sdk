// Target path: embrace-android-instrumentation-leaks/src/test/kotlin/io/embrace/android/embracesdk/instrumentation/leaks/LeakDetectorRedTeamTest.kt
// Run command: ./gradlew :embrace-android-instrumentation-leaks:testDebugUnitTest --tests "io.embrace.android.embracesdk.instrumentation.leaks.LeakDetectorRedTeamTest"
package io.embrace.android.embracesdk.instrumentation.leaks

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
internal class LeakDetectorRedTeamTest {

    // Finding 5a (regression from 9.5.0): When art.gc.gc-count is unavailable (returns null),
    // confirmed suspects have suspectedAtCycle=0 and cycleCount=0, so cyclesSurvived=0 and ALL leaks are dropped.
    // Fails at c9e594e9d; passed at 9.5.0 where cyclesSurvived = 0 - 0 + 1 = 1.
    @Test
    fun `Finding 5a confirmed suspect is still reported when art gc count stat is unavailable`() {
        val args = FakeInstrumentationArgs(RuntimeEnvironment.getApplication())
        val detector = LeakDetector(args.clock, FakeErrorHandler(), gcCycleCountReader = { null })
        val dataSource = LeakDetectionDataSource(args, detector)
        val leaked = Any()

        detector.trackOpened(leaked, TrackingSource.ACTIVITY)
        val ref = checkNotNull(
            detector.trackClosed(
                leaked,
                TrackingSource.ACTIVITY,
                LeakContext("activity", SessionIdsSnapshot("session-1", "part-1"), leaked.javaClass),
            ),
        )
        val confirmation = checkNotNull(detector.onSentinelReclaimed(ref))
        detector.onSentinelReclaimed(confirmation)

        dataSource.onPreSessionEnd()

        assertNotNull(
            "Confirmed leak was dropped from emb.memory_leak_suspects when gc-count returned null",
            args.destination.attributes[EmbSessionAttributes.EMB_MEMORY_LEAK_SUSPECTS],
        )
        assertNotNull(
            "Confirmed leak was dropped from emb.memory_leak_candidates when gc-count returned null",
            args.destination.attributes[EmbSessionAttributes.EMB_MEMORY_LEAK_CANDIDATES],
        )
    }

    // Finding 5b: When GC cycle N enqueues a confirming reference and onPreSessionEnd reads cycleCount=N
    // before emb-leak-detector dequeues and runs onSentinelReclaimed, suspectedAtCycle==N==previousReportedCycleCount,
    // so isNew is permanently false and the suspect's close time is NEVER sent in emb.memory_leak_candidates.
    // Fails at c9e594e9d.
    @Test
    fun `Finding 5b suspect confirmed after onPreSessionEnd read the same GC cycle still emits its close time once`() {
        var gcCycleCount = 5L
        val args = FakeInstrumentationArgs(RuntimeEnvironment.getApplication())
        val detector = LeakDetector(args.clock, FakeErrorHandler(), gcCycleCountReader = { gcCycleCount.toString() })
        val dataSource = LeakDetectionDataSource(args, detector)
        val leaked = Any()

        detector.trackOpened(leaked, TrackingSource.ACTIVITY)
        val ref = checkNotNull(
            detector.trackClosed(
                leaked,
                TrackingSource.ACTIVITY,
                LeakContext("activity", SessionIdsSnapshot("session-1", "part-1"), leaked.javaClass),
            ),
        )
        val confirmation = checkNotNull(detector.onSentinelReclaimed(ref))

        // GC #5 ran and incremented art.gc.gc-count to 5 and enqueued `confirmation`,
        // but Session Part 1 ends before emb-leak-detector wakes up to process `confirmation`.
        dataSource.onPreSessionEnd()
        args.destination.attributes.clear()

        // Now emb-leak-detector wakes up and processes `confirmation` while art.gc.gc-count is still 5.
        detector.onSentinelReclaimed(confirmation)

        // Session Part 2 ends after 2 more GC cycles (gcCycleCount = 7).
        gcCycleCount = 7L
        dataSource.onPreSessionEnd()

        val suspectsAttr = args.destination.attributes[EmbSessionAttributes.EMB_MEMORY_LEAK_SUSPECTS] as? String
        val candidatesAttr = args.destination.attributes[EmbSessionAttributes.EMB_MEMORY_LEAK_CANDIDATES] as? String
        assertEquals("2;part-1_session-1:activity|java.lang.Object|2", suspectsAttr)
        assertNotNull(
            "Confirmed suspect's close time was permanently omitted from emb.memory_leak_candidates (isNew was false)",
            candidatesAttr,
        )
    }
}
