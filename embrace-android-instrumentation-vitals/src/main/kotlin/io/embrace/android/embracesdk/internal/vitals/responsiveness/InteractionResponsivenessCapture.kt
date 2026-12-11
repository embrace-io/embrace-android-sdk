package io.embrace.android.embracesdk.internal.vitals.responsiveness

import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.VitalsCollector
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTracker
import io.embrace.android.embracesdk.internal.vitals.focalmoment.MainThreadBlock

/**
 * Marks a focal moment for report when the touch-down that opened it was dispatched at least [reportMs] late, or when the main
 * thread is blocked for at least [reportMs] during it. The dispatch delay is also passed to the [collector], so that every
 * period's vitals include it. Everything runs on the Vitals thread.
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

    // Blocks are only emitted while a focal moment is open, so one long enough always marks the open moment.
    @WorkerThread
    private fun onBlock(durationMs: Long) {
        if (durationMs >= reportMs) {
            tracker.markForReport()
        }
    }
}
