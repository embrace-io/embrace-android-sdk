package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.internal.arch.screen.ScreenStart
import io.embrace.android.embracesdk.internal.arch.screen.ScreenStop
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.semconv.EmbScreenVitalsAttributes
import java.util.WeakHashMap

/**
 * Writes each screen's vitals totals on its [ScreenStop]: the [collector]'s totals since its snapshot at the screen's [ScreenStart],
 * and the maximums since then. A stop is lined up with its start by the screen's tag, so an Activity
 * and a navigation screen open at once each get their own totals; a screen without a tag gets none. Totals that are zero are left
 * off.
 *
 * A focal moment's outcome, duration and histogram entry count when it ends, so a moment that a screen change ends lands on the
 * screen snapshotted next.
 */
internal class ScreenVitalsWriter(
    // Screen start and stop events are handled from it once subscribed.
    private val eventBus: EventBus,
    private val collector: VitalsCollector,
) : AutoCloseable {

    // Each open screen's start snapshot, by its tag, held weakly as a tag may be an Activity: a screen that never stops doesn't keep
    // it alive, though its stamps are then only freed by eviction. Guarded by itself, as screen sources don't promise a thread.
    private val openScreens = WeakHashMap<Any, VitalsSnapshot>()

    private val screenStartHandler = EventHandler(::onScreenStart)
    private val screenStopHandler = EventHandler(::onScreenStop)

    /**
     * Starts handling screen start and stop events. A stop is written ahead of anything registered after it, such as the recorder of
     * the `emb-screen` span, which reads what was written.
     */
    fun subscribe() {
        eventBus.addHandler(ScreenStart.KEY, screenStartHandler)
        eventBus.addHandler(ScreenStop.KEY, screenStopHandler)
    }

    /**
     * Stops handling screen events, freeing the stamps of screens still open.
     */
    override fun close() {
        eventBus.removeHandler(ScreenStart.KEY, screenStartHandler)
        eventBus.removeHandler(ScreenStop.KEY, screenStopHandler)
        val open = synchronized(openScreens) {
            openScreens.values.toList().also { openScreens.clear() }
        }
        open.forEach(::free)
    }

    private fun onScreenStart(start: ScreenStart) {
        val tag = start.screenTag ?: return
        val snapshot = collector.snapshot()
        val replaced = synchronized(openScreens) { openScreens.put(tag, snapshot) }
        // a start without a stop for the same screen: its stamps would otherwise be held until evicted
        replaced?.let(::free)
    }

    private fun onScreenStop(stop: ScreenStop) {
        val tag = stop.screenTag ?: return
        val start = synchronized(openScreens) { openScreens.remove(tag) } ?: return
        val totals = collector.totalsSince(start)
        val longestStuckMs = collector.stuckRunMs.takeMax(start.longestStuckStamp)
        val longestBlockMs = collector.blockMs.takeMax(start.longestBlockStamp)
        // a screen doesn't report its worst group; read only to free the stamp
        collector.groupDroppedFramesMax.takeMax(start.worstGroupStamp)

        stop.setNonZero(EmbScreenVitalsAttributes.SMOOTHNESS_DROPPED_FRAMES, totals.droppedFrames)
        stop.setNonZero(EmbScreenVitalsAttributes.SMOOTHNESS_EXPECTED_FRAMES, totals.expectedFrames)
        stop.setNonZero(EmbScreenVitalsAttributes.SMOOTHNESS_SETTLED_FOCAL_MOMENTS, totals.settledMoments)
        stop.setNonZero(EmbScreenVitalsAttributes.SMOOTHNESS_INTERRUPTED_FOCAL_MOMENTS, totals.interruptedMoments)
        stop.setNonZero(EmbScreenVitalsAttributes.SMOOTHNESS_TIMEOUT_FOCAL_MOMENTS, totals.timeoutMoments)
        stop.setNonZero(EmbScreenVitalsAttributes.SMOOTHNESS_SUCCESSFUL_FOCAL_MOMENTS, totals.successfulMoments)
        if (totals.focalJankNanos > 0L) {
            stop.setAttribute(
                EmbScreenVitalsAttributes.SMOOTHNESS_FOCAL_NORMALIZED_DROPPED_FRAMES,
                totals.focalNormalizedDroppedFrames.toString(),
            )
        }
        stop.setNonZero(EmbScreenVitalsAttributes.SMOOTHNESS_FOCAL_DURATION_MS, totals.focalDurationMs)
        if (!totals.focalMomentDurations.isEmpty) {
            stop.setAttribute(EmbScreenVitalsAttributes.SMOOTHNESS_FOCAL_MOMENT_DURATIONS, totals.focalMomentDurations.toString())
        }
        // 0 when there was nothing to measure, and -1 if the stamp was evicted
        stop.setNonZero(EmbScreenVitalsAttributes.SMOOTHNESS_LONGEST_STUCK_MS, longestStuckMs.toLong())
        stop.setNonZero(EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_TOTAL_BLOCKED_MS, totals.totalBlockedMs)
        stop.setNonZero(EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_BLOCK_COUNT, totals.blockCount)
        stop.setNonZero(EmbScreenVitalsAttributes.INTERACTION_RESPONSIVENESS_LONGEST_BLOCK_MS, longestBlockMs.toLong())
    }

    private fun free(start: VitalsSnapshot) {
        collector.groupDroppedFramesMax.takeMax(start.worstGroupStamp)
        collector.stuckRunMs.takeMax(start.longestStuckStamp)
        collector.blockMs.takeMax(start.longestBlockStamp)
    }

    private fun ScreenStop.setNonZero(key: String, value: Long) {
        if (value > 0L) {
            setAttribute(key, value.toString())
        }
    }
}
