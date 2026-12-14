package io.embrace.android.embracesdk.internal.vitals

import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.arch.vitals.FocalOutcome
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.focalmoment.MainThreadBlock
import io.embrace.android.embracesdk.internal.vitals.util.Histogram
import io.embrace.android.embracesdk.internal.vitals.util.MaxBuffer

/**
 * Always-on cumulative vitals totals for all of our tracked vitals. Consumers (such as screens) take a [snapshot] when they
 * start, and read the vitals for the time since with [totalsSince].
 *
 * Maximums can't be subtracted, so each one is kept in a [MaxBuffer]. A [snapshot] stamps them all when a consumer starts, and
 * [totalsSince] reads them with the totals when it ends.
 */
internal class VitalsCollector(
    // Main-thread block events are handled from it once subscribed.
    private val eventBus: EventBus,
) : FrameListener, AutoCloseable {

    // Guards the counters, which other threads read, so a snapshot never sees a frame or block half-counted. The rest of the state is
    // only used on the Vitals thread, and the MaxBuffers are lock-free.
    private val lock = Any()
    private var expectedFrames = 0L
    private var droppedFrames = 0L
    private var jankNanos = 0L
    private var totalBlockedMs = 0L
    private var blockCount = 0L

    // Focal moment totals; see AbstractVitalsCounts.
    private var settledMoments = 0L
    private var interruptedMoments = 0L
    private var timeoutMoments = 0L
    private var successfulMoments = 0L
    private var focalDurationMs = 0L
    private var focalJankNanos = 0L
    private val focalMomentDurations = Histogram.ofEdges(250L, 500L, 1_000L, 2_500L, 5_000L)

    // Whether a focal moment is open, so that its frames' jank counts as focal. Only used on the Vitals thread.
    private var focalOpen = false

    // The jank so far in the current janky frame group, which starts at groupStartNanos, or 0 before any. Only used on the Vitals
    // thread.
    private var groupJankNanos = 0L

    // The wall time so far of the current stuck run, or 0 when the latest frame was on time. Only used on the Vitals thread.
    private var stuckRunNanos = 0L

    /**
     * The dropped frames of the latest janky frame's group, in whole 60fps reference frames: the jank of the janky frames that became
     * visible in the second from the group's [groupStartNanos], capped at a second's worth. Updated on every janky frame, so it is
     * the gate value to read right after one. Written and read only on the Vitals thread, by frame listeners, so it is a plain field.
     */
    var groupDroppedFrames: Int = 0
        private set

    /**
     * When the latest janky frame's group started: its first janky frame's dispatch, when the engine began rendering it, on the
     * `SystemClock.uptimeMillis` timebase in nanoseconds. A focal moment that counts the group is back-dated to it, so the moment
     * covers all the jank its worst group counts. Updated with [groupDroppedFrames], and like it only on the Vitals thread.
     */
    var groupStartNanos: Long = 0L
        private set

    /**
     * The worst [groupDroppedFrames], sampled on every janky frame. Any stamped period of frames (including one stamped while a
     * group is in progress) will include all the jank that should be associated with it.
     */
    val groupDroppedFramesMax: MaxBuffer = MaxBuffer()

    /**
     * The longest run of consecutive janky frames, in ms of wall time, sampled on every janky frame. Any stamped period of frames
     * (including one stamped while a run is in progress) will include all the jank that should be associated with it.
     */
    val stuckRunMs: MaxBuffer = MaxBuffer()

    /**
     * The longest main-thread block, in ms.
     */
    val blockMs: MaxBuffer = MaxBuffer()

    /**
     * The longest dispatch delay of a touch-down that opened a focal moment, in ms, as reported with [onDispatchDelay].
     */
    val dispatchDelayMs: MaxBuffer = MaxBuffer()

    private val blockHandler = EventHandler<MainThreadBlock> { block -> onBlock(block.durationMs) }
    private val focalMomentStartHandler = EventHandler<FocalMomentStart> { focalOpen = true }
    private val focalMomentEndHandler = EventHandler(::onFocalMomentEnd)

    fun subscribe() {
        eventBus.addHandler(MainThreadBlock.KEY, blockHandler)
        eventBus.addHandler(FocalMomentStart.KEY, focalMomentStartHandler)
        eventBus.addHandler(FocalMomentEnd.KEY, focalMomentEndHandler)
    }

    override fun close() {
        eventBus.removeHandler(MainThreadBlock.KEY, blockHandler)
        eventBus.removeHandler(FocalMomentStart.KEY, focalMomentStartHandler)
        eventBus.removeHandler(FocalMomentEnd.KEY, focalMomentEndHandler)
    }

    /**
     * The dropped and expected frames counted so far. Unlike [snapshot] this doesn't allocate, so it suits a period that starts
     * often, such as a screen.
     */
    fun frameCounts(): FrameCounts = synchronized(lock) { FrameCounts(droppedFrames, expectedFrames) }

    /**
     * The totals counted so far, holding no stamps, for the start of a period that only needs totals.
     */
    fun snapshotTotalsOnly(): VitalsSnapshot = synchronized(lock) {
        snapshotWith(VitalsSnapshot.NO_STAMP, VitalsSnapshot.NO_STAMP, VitalsSnapshot.NO_STAMP, VitalsSnapshot.NO_STAMP)
    }

    /**
     * The totals counted so far, with a stamp on each maximum taken at the same point, for the start of a period. Each snapshot must
     * be passed to [totalsSince] or [release] exactly once, as described on [VitalsSnapshot].
     */
    fun snapshot(): VitalsSnapshot = synchronized(lock) {
        // Stamped with the totals. The maximums are sampled after the lock is released, so a frame or block counted just before
        // the snapshot can still raise its maximums, as a run or group already in progress counts in full.
        snapshotWith(groupDroppedFramesMax.stamp(), stuckRunMs.stamp(), blockMs.stamp(), dispatchDelayMs.stamp())
    }

    /**
     * Frees [start]'s stamps without reading its totals, for a period that ends without reporting them.
     */
    fun release(start: VitalsSnapshot) {
        groupDroppedFramesMax.takeMax(start.worstGroupStamp)
        stuckRunMs.takeMax(start.longestStuckStamp)
        blockMs.takeMax(start.longestBlockStamp)
        dispatchDelayMs.takeMax(start.longestDispatchDelayStamp)
    }

    // Called under lock.
    private fun snapshotWith(
        worstGroupStamp: Long,
        longestStuckStamp: Long,
        longestBlockStamp: Long,
        longestDispatchDelayStamp: Long,
    ): VitalsSnapshot =
        VitalsSnapshot(
            expectedFrames = expectedFrames,
            droppedFrames = droppedFrames,
            jankNanos = jankNanos,
            totalBlockedMs = totalBlockedMs,
            blockCount = blockCount,
            settledMoments = settledMoments,
            interruptedMoments = interruptedMoments,
            timeoutMoments = timeoutMoments,
            successfulMoments = successfulMoments,
            focalDurationMs = focalDurationMs,
            focalJankNanos = focalJankNanos,
            focalMomentDurations = focalMomentDurations.copy(),
            worstGroupStamp = worstGroupStamp,
            longestStuckStamp = longestStuckStamp,
            longestBlockStamp = longestBlockStamp,
            longestDispatchDelayStamp = longestDispatchDelayStamp,
        )

    /**
     * The totals counted since [start] was taken, with the maximums sampled since then. This frees [start]'s stamps, so each
     * snapshot must be passed to this or [release] exactly once. A stamp that was evicted or never taken reads as 0.
     */
    fun totalsSince(start: VitalsSnapshot): VitalsTotals {
        // read outside the lock, as MaxBuffer is lock-free and its samples are taken outside the lock too
        val worstWindowDroppedFrames = groupDroppedFramesMax.takeMax(start.worstGroupStamp).coerceAtLeast(0)
        val longestStuckMs = stuckRunMs.takeMax(start.longestStuckStamp).coerceAtLeast(0)
        val longestBlockMs = blockMs.takeMax(start.longestBlockStamp).coerceAtLeast(0)
        val longestDispatchDelayMs = dispatchDelayMs.takeMax(start.longestDispatchDelayStamp).coerceAtLeast(0)
        return synchronized(lock) {
            totalsWith(start, worstWindowDroppedFrames, longestStuckMs, longestBlockMs, longestDispatchDelayMs)
        }
    }

    // Called under lock.
    private fun totalsWith(
        start: VitalsSnapshot,
        worstWindowDroppedFrames: Int,
        longestStuckMs: Int,
        longestBlockMs: Int,
        longestDispatchDelayMs: Int,
    ): VitalsTotals =
        VitalsTotals(
            expectedFrames = expectedFrames - start.expectedFrames,
            droppedFrames = droppedFrames - start.droppedFrames,
            jankNanos = jankNanos - start.jankNanos,
            totalBlockedMs = totalBlockedMs - start.totalBlockedMs,
            blockCount = blockCount - start.blockCount,
            settledMoments = settledMoments - start.settledMoments,
            interruptedMoments = interruptedMoments - start.interruptedMoments,
            timeoutMoments = timeoutMoments - start.timeoutMoments,
            successfulMoments = successfulMoments - start.successfulMoments,
            focalDurationMs = focalDurationMs - start.focalDurationMs,
            focalJankNanos = focalJankNanos - start.focalJankNanos,
            focalMomentDurations = focalMomentDurations - start.focalMomentDurations,
            worstWindowDroppedFrames = worstWindowDroppedFrames,
            longestStuckMs = longestStuckMs,
            longestBlockMs = longestBlockMs,
            longestDispatchDelayMs = longestDispatchDelayMs,
        )

    @WorkerThread
    override fun onFrame(
        vsyncNanos: Long,
        frameDispatchNanos: Long,
        jankNanos: Long,
        stuckNanos: Long,
        expectedFrames: Int,
    ) {
        val expected = expectedFrames.coerceAtLeast(1).toLong()
        synchronized(lock) {
            this.expectedFrames += expected
            if (jankNanos > 0L) {
                // every vsync but the one it appeared on was dropped
                droppedFrames += expected - 1L
                this.jankNanos += jankNanos
                if (focalOpen) {
                    // the tracker is ahead of the collector, so a frame that ends a moment has already closed it
                    focalJankNanos += jankNanos
                }
            }
        }
        if (jankNanos > 0L) {
            sampleJankyFrame(vsyncNanos, frameDispatchNanos, jankNanos, stuckNanos)
        } else {
            // an on-time frame ends the stuck run
            stuckRunNanos = 0L
        }
    }

    // Adds a janky frame to its group and to the stuck run, and samples both. Called outside the lock, as it only touches Vitals-thread
    // fields and lock-free buffers.
    @WorkerThread
    private fun sampleJankyFrame(vsyncNanos: Long, frameDispatchNanos: Long, jankNanos: Long, stuckNanos: Long) {
        if (groupJankNanos == 0L || vsyncNanos - groupStartNanos >= GROUP_NANOS) {
            groupStartNanos = frameDispatchNanos
            groupJankNanos = 0L
        }
        groupJankNanos += jankNanos
        val cappedJankNanos = minOf(groupJankNanos, GROUP_NANOS)
        groupDroppedFrames = ((cappedJankNanos * REFERENCE_FRAMES_PER_SECOND + GROUP_NANOS / 2) / GROUP_NANOS).toInt()
        groupDroppedFramesMax.sample(groupDroppedFrames)
        stuckRunNanos += stuckNanos
        stuckRunMs.sample(stuckRunNanos.nanosToMillis().toIntMs())
    }

    @WorkerThread
    private fun onFocalMomentEnd(end: FocalMomentEnd) {
        val durationMs = (end.endUptimeNanos - end.startUptimeNanos).nanosToMillis()
        focalOpen = false
        synchronized(lock) {
            when (end.outcome) {
                FocalOutcome.Settled -> settledMoments++
                FocalOutcome.Interrupted -> interruptedMoments++
                FocalOutcome.Timeout -> timeoutMoments++
            }
            if (!end.reported) {
                successfulMoments++
            }
            focalDurationMs += durationMs
            focalMomentDurations.record(durationMs)
        }
    }

    @WorkerThread
    private fun onBlock(durationMs: Long) {
        synchronized(lock) {
            totalBlockedMs += durationMs
            blockCount++
        }
        blockMs.sample(durationMs.toIntMs())
    }

    /**
     * Records the dispatch delay of the touch-down that opened a focal moment, which is how long it waited before the main thread
     * processed it.
     */
    @WorkerThread
    fun onDispatchDelay(delayMs: Long) {
        dispatchDelayMs.sample(delayMs.toIntMs())
    }

    private fun Long.toIntMs(): Int = coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private companion object {
        const val GROUP_NANOS = 1_000_000_000L
        const val REFERENCE_FRAMES_PER_SECOND = 60L
    }
}
