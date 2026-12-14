// Target path: embrace-android-instrumentation-vitals/src/test/kotlin/io/embrace/android/embracesdk/internal/vitals/VitalsCollectorRedTeamTest.kt
// Run command: ./gradlew :embrace-android-instrumentation-vitals:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.vitals.VitalsCollectorRedTeamTest"
package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.arch.screen.ScreenSource
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentType
import io.embrace.android.embracesdk.internal.arch.vitals.FocalOutcome
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.vitals.focalmoment.MainThreadBlock
import io.embrace.android.embracesdk.internal.vitals.util.MaxBuffer
import io.embrace.android.embracesdk.semconv.EmbScreenVitalsAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

internal class VitalsCollectorRedTeamTest {

    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var eventBus: EventBus
    private lateinit var collector: VitalsCollector
    private lateinit var writer: ScreenVitalsWriter

    @Before
    fun setUp() {
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        eventBus = EventBus(errorHandler)
        collector = VitalsCollector(eventBus).apply { subscribe() }
        writer = ScreenVitalsWriter(eventBus, collector).apply { subscribe() }
    }

    // C11-V1 & V2: expectedFrames <= 0 coerces to 1; janky frame with expectedFrames == 1 adds 0 dropped frames
    @Test
    fun `C11 V1 V2 non-positive expectedFrames coerces to 1 and janky single-vsync frame drops zero`() {
        val start = collector.snapshotTotalsOnly()
        collector.onFrame(vsyncNanos = 100L, frameDispatchNanos = 80L, jankNanos = 0L, stuckNanos = 0L, expectedFrames = 0)
        collector.onFrame(vsyncNanos = 200L, frameDispatchNanos = 180L, jankNanos = 0L, stuckNanos = 0L, expectedFrames = -5)
        collector.onFrame(vsyncNanos = 300L, frameDispatchNanos = 250L, jankNanos = 16_666_666L, stuckNanos = 16_666_666L, expectedFrames = 1)

        val totals = collector.totalsSince(start)
        assertEquals(3L, totals.frameCount)
        assertEquals(3L, totals.expectedFrames)
        assertEquals(0L, totals.droppedFrames)
        assertEquals(16_666_666L, totals.jankNanos)
    }

    // C11-V5: block duration clamped at Int.MAX_VALUE in MaxBuffer, totalBlockedMs keeps full Long
    @Test
    fun `C11 V5 block exceeding Int MAX_VALUE clamps in MaxBuffer while preserving Long total`() {
        val snap = collector.snapshot()
        val huge = Int.MAX_VALUE.toLong() + 500L
        eventBus.emit(MainThreadBlock.KEY, MainThreadBlock(huge))

        val totals = collector.totalsSince(snap)
        assertEquals(huge, totals.totalBlockedMs)
        assertEquals(1L, totals.blockCount)
        assertEquals(Int.MAX_VALUE, collector.blockMs.takeMax(snap.longestBlockStamp))
        collector.groupDroppedFramesMax.takeMax(snap.worstGroupStamp)
        collector.stuckRunMs.takeMax(snap.longestStuckStamp)
    }

    // C11-V7: FocalMomentEnd without preceding FocalMomentStart records outcome and leaves focalOpen false
    @Test
    fun `C11 V7 FocalMomentEnd without FocalMomentStart records outcome and keeps focalOpen false`() {
        val snap = collector.snapshotTotalsOnly()
        collector.onFrame(100L, 80L, 50_000_000L, 50_000_000L, 4)
        eventBus.emit(FocalMomentEnd.KEY, FocalMomentEnd(FocalMomentType.Interaction, FocalOutcome.Settled, 0L, 0L, 100_000_000L, false))

        val totals = collector.totalsSince(snap)
        assertEquals(0L, totals.focalJankNanos)
        assertEquals(1L, totals.settledMoments)
        assertEquals(1L, totals.successfulMoments)
        assertEquals(100L, totals.focalDurationMs)
    }

    // C11-V13: throwing handler registered before collector does not block collector from counting
    @Test
    fun `C11 V13 throwing handler on MainThreadBlock does not prevent collector counting`() {
        val freshBus = EventBus(errorHandler)
        freshBus.addHandler(MainThreadBlock.KEY) { throw RuntimeException("boom") }
        val localCollector = VitalsCollector(freshBus).apply { subscribe() }
        val snap = localCollector.snapshotTotalsOnly()

        freshBus.emit(MainThreadBlock.KEY, MainThreadBlock(150L))
        assertEquals(150L, localCollector.totalsSince(snap).totalBlockedMs)
        localCollector.close()
    }

    // C11-V21 / Finding 2a: MaxBuffer concurrent stamp() and sample() must remain linearizable (no cross-generation steal)
    // Fails intermittently at c9e594e9d due to duplicate-generation stamp race in MaxBuffer.stamp() / takeMax().
    @Test
    fun `C11 V21 MaxBuffer concurrent stamp and sample never lets a later stamp steal an earlier stamp's maximum`() {
        repeat(20_000) {
            val buffer = MaxBuffer()
            val stampA = buffer.stamp()
            val ready = CountDownLatch(2)
            val go = CountDownLatch(1)
            var stampB = -1L

            val tSample = thread {
                ready.countDown()
                go.await()
                buffer.sample(500)
            }
            val tStamp = thread {
                ready.countDown()
                go.await()
                stampB = buffer.stamp()
            }
            ready.await()
            go.countDown()
            tSample.join()
            tStamp.join()

            val maxB = buffer.takeMax(stampB)
            val maxA = buffer.takeMax(stampA)
            assertFalse(
                "Non-linearizable steal: stampA lost sample(500) (maxA=$maxA) while stampB stole it (maxB=$maxB)",
                maxA == 0 && maxB == 500,
            )
        }
    }

    // C11-V24: more than 7 concurrently open screens evicts oldest stamp and omits longest_stuck_ms on stop
    @Test
    fun `C11 V24 eighth open screen evicts the oldest screen's stamps and stop omits longest_stuck_ms`() {
        val tags = List(8) { Any() }
        eventBus.emit(ScreenStart.KEY, ScreenStart("s0", ScreenSource.Navigation, 0, 0L, tags[0]))
        collector.onFrame(100_000_000L, 0L, 100_000_000L, 100_000_000L, 7)

        for (i in 1..7) {
            eventBus.emit(ScreenStart.KEY, ScreenStart("s$i", ScreenSource.Navigation, i, i.toLong(), tags[i]))
            collector.onFrame((i + 1) * 100_000_000L, i * 100_000_000L, 50_000_000L, 50_000_000L, 4)
        }

        val stop0 = ScreenStop(ScreenSource.Navigation, 0, 100L, ScreenStop.Reason.Hidden, tags[0])
        eventBus.emit(ScreenStop.KEY, stop0)
        // Dropped frames are still present, while longest_stuck_ms was evicted (-1 -> omitted)
        assertTrue(stop0.writtenAttributes().containsKey(EmbScreenVitalsAttributes.SMOOTHNESS_DROPPED_FRAMES))
        assertNull(stop0.writtenAttributes()[EmbScreenVitalsAttributes.SMOOTHNESS_LONGEST_STUCK_MS])
    }

    // C11-V26: second ScreenStart for the same tag frees the replaced snapshot's stamps
    @Test
    fun `C11 V26 repeated start with same tag frees previous stamps without evicting other screens`() {
        val longLived = Any()
        val repeated = Any()
        eventBus.emit(ScreenStart.KEY, ScreenStart("long", ScreenSource.Activity, 1, 0L, longLived))
        collector.onFrame(100_000_000L, 0L, 100_000_000L, 100_000_000L, 7)

        repeat(20) {
            eventBus.emit(ScreenStart.KEY, ScreenStart("rep", ScreenSource.Activity, 2, it.toLong(), repeated))
            collector.onFrame((it + 2) * 100_000_000L, 0L, 0L, 0L, 1)
        }

        val stopLong = ScreenStop(ScreenSource.Activity, 1, 100L, ScreenStop.Reason.Hidden, longLived)
        eventBus.emit(ScreenStop.KEY, stopLong)
        assertEquals("100", stopLong.writtenAttributes()[EmbScreenVitalsAttributes.SMOOTHNESS_LONGEST_STUCK_MS])
    }

    // C11-V32: writer.close() frees stamps held by open screens
    @Test
    fun `C11 V32 closing ScreenVitalsWriter frees open screen stamps`() {
        val openTags = List(6) { Any() }
        openTags.forEachIndexed { idx, tag ->
            eventBus.emit(ScreenStart.KEY, ScreenStart("s$idx", ScreenSource.Activity, idx, 0L, tag))
        }
        val otherStamp = collector.stuckRunMs.stamp()
        collector.onFrame(100_000_000L, 0L, 100_000_000L, 100_000_000L, 7)

        writer.close()

        // All 6 writer slots were freed, so taking 6 new stamps must NOT evict otherStamp
        val newStamps = List(6) { collector.stuckRunMs.stamp() }
        assertEquals(100, collector.stuckRunMs.takeMax(otherStamp))
        newStamps.forEach { collector.stuckRunMs.takeMax(it) }
    }

    // Finding 3: Navigation screen left open while its Activity pauses misattributes another Activity's vitals
    // Fails at c9e594e9d because ScreenVitalsWriter counts all collector frames/blocks while Activity A is paused.
    @Test
    fun `Finding 3 backgrounded navigation screen should not attribute another Activity's frames and blocks to itself`() {
        val activityA = Any()
        val navScreenA = Any()
        val activityB = Any()

        // Activity A + its Nav destination Home start
        eventBus.emit(ScreenStart.KEY, ScreenStart("ActivityA", ScreenSource.Activity, 1, 10L, activityA))
        eventBus.emit(ScreenStart.KEY, ScreenStart("Home", ScreenSource.Navigation, 1, 11L, navScreenA))

        // Activity A pauses while Activity B opens on top (NavControllerTracker does NOT stop Home on pause)
        eventBus.emit(ScreenStop.KEY, ScreenStop(ScreenSource.Activity, 1, 20L, ScreenStop.Reason.Hidden, activityA))
        eventBus.emit(ScreenStart.KEY, ScreenStart("ActivityB", ScreenSource.Activity, 2, 21L, activityB))

        // Jank and blocks happen exclusively on Activity B
        collector.onFrame(100_000_000L, 0L, 100_000_000L, 100_000_000L, 7)
        eventBus.emit(MainThreadBlock.KEY, MainThreadBlock(400L))

        // Activity B finishes; Activity A destroys and stops Home
        eventBus.emit(ScreenStop.KEY, ScreenStop(ScreenSource.Activity, 2, 30L, ScreenStop.Reason.Hidden, activityB))
        val homeStop = ScreenStop(ScreenSource.Navigation, 1, 40L, ScreenStop.Reason.Hidden, navScreenA)
        eventBus.emit(ScreenStop.KEY, homeStop)

        assertNull(
            "Activity B's dropped frames were misattributed to paused navigation screen Home",
            homeStop.writtenAttributes()[EmbScreenVitalsAttributes.SMOOTHNESS_DROPPED_FRAMES],
        )
        assertNull(
            "Activity B's main-thread block was misattributed to paused navigation screen Home",
            homeStop.writtenAttributes()[EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_TOTAL_BLOCKED_MS],
        )
    }
}
