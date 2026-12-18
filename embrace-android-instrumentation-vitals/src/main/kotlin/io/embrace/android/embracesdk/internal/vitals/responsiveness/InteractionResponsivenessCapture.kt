package io.embrace.android.embracesdk.internal.vitals.responsiveness

import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.VitalsCollector
import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTracker
import io.embrace.android.embracesdk.internal.vitals.focalmoment.MainThreadBlock

/**
 * Captures the interaction responsiveness of each focal moment: the dispatch delay of the touch-down that opened it, taken from its
 * [FocalMomentStart], and the [MainThreadBlock]s reported before its [FocalMomentEnd]. The dispatch delay is also passed to the
 * [collector], so that every period's vitals include it. A dispatch delay or block of at least [reportMs] marks the moment for report; only
 * a reported moment emits an [InteractionResponsivenessResult]. Everything runs on the Vitals thread.
 */
internal class InteractionResponsivenessCapture(
    // Focal moment start, block and end events are handled from it once subscribed.
    private val eventBus: EventBus,
    private val emit: (InteractionResponsivenessResult) -> Unit,
    private val collector: VitalsCollector,
    private val blockThresholdMs: Long,
    private val probeIntervalMs: Long,
    private val reportMs: Long,
    // Its open moment is marked for report.
    private val tracker: FocalMomentTracker,
) : AutoCloseable {

    // The earlier of the opening touch-down's event and processed times, or NO_INPUT if no touch-down opened the moment.
    private var inputStartMs = FocalMomentStart.NO_INPUT
    private var dispatchDelayMs = NO_DISPATCH_DELAY
    private var longestBlockMs = 0L
    private var totalBlockedMs = 0L
    private var blockCount = 0

    private val focalMomentStartHandler = EventHandler(::onFocalMomentStart)
    private val blockHandler = EventHandler<MainThreadBlock> { block -> onBlock(block.durationMs) }
    private val focalMomentEndHandler = EventHandler(::onFocalMomentEnd)

    /**
     * Starts handling focal moment start, block and end events.
     */
    fun subscribe() {
        eventBus.addHandler(FocalMomentStart.KEY, focalMomentStartHandler)
        eventBus.addHandler(MainThreadBlock.KEY, blockHandler)
        eventBus.addHandler(FocalMomentEnd.KEY, focalMomentEndHandler)
    }

    /**
     * Stops handling focal moment events.
     */
    override fun close() {
        eventBus.removeHandler(FocalMomentStart.KEY, focalMomentStartHandler)
        eventBus.removeHandler(MainThreadBlock.KEY, blockHandler)
        eventBus.removeHandler(FocalMomentEnd.KEY, focalMomentEndHandler)
    }

    @WorkerThread
    private fun onFocalMomentStart(start: FocalMomentStart) {
        longestBlockMs = 0L
        totalBlockedMs = 0L
        blockCount = 0
        if (start.hasInput) {
            inputStartMs = minOf(start.inputEventUptimeMs, start.inputProcessedUptimeMs)
            dispatchDelayMs = maxOf(start.inputProcessedUptimeMs - start.inputEventUptimeMs, 0L)
            collector.onDispatchDelay(dispatchDelayMs)
            if (dispatchDelayMs >= reportMs) {
                tracker.markForReport()
            }
        } else {
            inputStartMs = FocalMomentStart.NO_INPUT
            dispatchDelayMs = NO_DISPATCH_DELAY
        }
    }

    // Blocks are only emitted while a focal moment is open, so each belongs to the moment since the last start.
    @WorkerThread
    private fun onBlock(durationMs: Long) {
        if (durationMs > longestBlockMs) {
            longestBlockMs = durationMs
        }
        totalBlockedMs += durationMs
        blockCount++
        if (durationMs >= reportMs) {
            tracker.markForReport()
        }
    }

    @WorkerThread
    private fun onFocalMomentEnd(end: FocalMomentEnd) {
        if (!end.reported) {
            return
        }
        // from the opening touch-down, or from the start of the moment's final window if no touch-down opened it
        val startNanos = if (inputStartMs == FocalMomentStart.NO_INPUT) end.startUptimeNanos else inputStartMs.millisToNanos()
        emit(
            InteractionResponsivenessResult(
                outcome = end.outcome,
                startTimeMs = end.startEpochMs + (startNanos - end.startUptimeNanos).nanosToMillis(),
                durationMs = (end.endUptimeNanos - startNanos).nanosToMillis(),
                dispatchDelayMs = if (dispatchDelayMs == NO_DISPATCH_DELAY) null else dispatchDelayMs,
                longestBlockMs = longestBlockMs,
                totalBlockedMs = totalBlockedMs,
                blockCount = blockCount,
                blockThresholdMs = blockThresholdMs,
                probeIntervalMs = probeIntervalMs,
            ),
        )
    }

    private companion object {
        const val NO_DISPATCH_DELAY = -1L
    }
}
