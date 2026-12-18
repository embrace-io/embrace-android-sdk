package io.embrace.android.embracesdk.internal.vitals.responsiveness

import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.VitalsCollector
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTracker
import io.embrace.android.embracesdk.internal.vitals.focalmoment.MainThreadBlock

/**
 * The interaction responsiveness gate: marks a focal moment for report on the [tracker] when the dispatch delay of the touch-down
 * that opened it, taken from its [FocalMomentStart], or a [MainThreadBlock] during it, lasts at least [reportMs]. The dispatch delay
 * is also reported to the [collector], so every period's vitals carry it. It reports nothing itself: a reported moment's vitals come
 * from the collector. Everything runs on the Vitals thread.
 */
internal class InteractionResponsivenessCapture(
    // Focal moment start and block events are handled from it once subscribed.
    private val eventBus: EventBus,
    private val collector: VitalsCollector,
    private val reportMs: Long,
    // Its open moment is marked for report.
    private val tracker: FocalMomentTracker,
) : AutoCloseable {

    private val focalMomentStartHandler = EventHandler(::onFocalMomentStart)
    private val blockHandler = EventHandler<MainThreadBlock> { block -> onBlock(block.durationMs) }

    /**
     * Starts handling focal moment start and block events.
     */
    fun subscribe() {
        eventBus.addHandler(FocalMomentStart.KEY, focalMomentStartHandler)
        eventBus.addHandler(MainThreadBlock.KEY, blockHandler)
    }

    /**
     * Stops handling focal moment start and block events.
     */
    override fun close() {
        eventBus.removeHandler(FocalMomentStart.KEY, focalMomentStartHandler)
        eventBus.removeHandler(MainThreadBlock.KEY, blockHandler)
    }

    @WorkerThread
    private fun onFocalMomentStart(start: FocalMomentStart) {
        if (!start.hasInput) {
            return
        }
        val dispatchDelayMs = maxOf(start.inputProcessedUptimeMs - start.inputEventUptimeMs, 0L)
        collector.onDispatchDelay(dispatchDelayMs)
        if (dispatchDelayMs >= reportMs) {
            tracker.markForReport()
        }
    }

    // Blocks are only emitted while a focal moment is open, so each marks the open moment.
    @WorkerThread
    private fun onBlock(durationMs: Long) {
        if (durationMs >= reportMs) {
            tracker.markForReport()
        }
    }
}
