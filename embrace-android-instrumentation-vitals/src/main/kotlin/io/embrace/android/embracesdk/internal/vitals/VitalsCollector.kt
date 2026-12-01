package io.embrace.android.embracesdk.internal.vitals

import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.focalmoment.MainThreadBlock

/**
 * Always-on cumulative vitals totals for all of our tracked vitals. Consumers (such as screens) take a [snapshot] when they
 * start, and read the vitals for the time since with [totalsSince].
 */
internal class VitalsCollector(
    // Main-thread block events are handled from it once subscribed.
    private val eventBus: EventBus,
) : FrameListener, AutoCloseable {

    // Guards every total, so a snapshot never sees a frame or block half-counted.
    private val lock = Any()
    private var frameCount = 0L
    private var expectedFrames = 0L
    private var droppedFrames = 0L
    private var jankNanos = 0L
    private var totalBlockedMs = 0L
    private var blockCount = 0L

    private val blockHandler = EventHandler<MainThreadBlock> { block -> onBlock(block.durationMs) }

    fun subscribe() {
        eventBus.addHandler(MainThreadBlock.KEY, blockHandler)
    }

    override fun close() {
        eventBus.removeHandler(MainThreadBlock.KEY, blockHandler)
    }

    /**
     * The totals counted so far, for the start of a period.
     */
    fun snapshot(): VitalsSnapshot = synchronized(lock) {
        VitalsSnapshot(
            frameCount = frameCount,
            expectedFrames = expectedFrames,
            droppedFrames = droppedFrames,
            jankNanos = jankNanos,
            totalBlockedMs = totalBlockedMs,
            blockCount = blockCount,
        )
    }

    /**
     * The totals counted since [start] was taken.
     */
    fun totalsSince(start: VitalsSnapshot): VitalsTotals = synchronized(lock) {
        VitalsTotals(
            frameCount = frameCount - start.frameCount,
            expectedFrames = expectedFrames - start.expectedFrames,
            droppedFrames = droppedFrames - start.droppedFrames,
            jankNanos = jankNanos - start.jankNanos,
            totalBlockedMs = totalBlockedMs - start.totalBlockedMs,
            blockCount = blockCount - start.blockCount,
        )
    }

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
            frameCount++
            this.expectedFrames += expected
            if (jankNanos > 0L) {
                // every vsync but the one it appeared on was dropped
                droppedFrames += expected - 1L
                this.jankNanos += jankNanos
            }
        }
    }

    @WorkerThread
    private fun onBlock(durationMs: Long) {
        synchronized(lock) {
            totalBlockedMs += durationMs
            blockCount++
        }
    }
}
