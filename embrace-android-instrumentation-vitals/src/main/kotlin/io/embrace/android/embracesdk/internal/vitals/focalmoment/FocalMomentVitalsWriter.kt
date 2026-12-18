package io.embrace.android.embracesdk.internal.vitals.focalmoment

import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentStart
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.VitalsCollector
import io.embrace.android.embracesdk.internal.vitals.VitalsSnapshot
import io.embrace.android.embracesdk.internal.vitals.writePeriodVitals
import java.util.concurrent.atomic.AtomicReference

/**
 * Writes each reported focal moment's vitals on its [FocalMomentEnd]: the [collector]'s totals since its snapshot at the moment's
 * [FocalMomentStart], and the maximums since then, through [writePeriodVitals], so a moment carries the same vitals as a screen. A
 * moment that isn't reported gets nothing written, but its snapshot is still released.
 *
 * Its start handler runs ahead of every handler at [EventBus.DEFAULT_ORDER], so the snapshot is stamped before a capture samples the
 * moment's own values into the collector, such as the dispatch delay of the touch-down that opened it.
 *
 * Start and end events arrive on the Vitals thread, but [close] may not, so the held snapshot is handed over atomically: whichever of
 * an end and [close] takes it reads or releases its stamps, exactly once.
 */
internal class FocalMomentVitalsWriter(
    // Focal moment start and end events are handled from it once subscribed.
    private val eventBus: EventBus,
    private val collector: VitalsCollector,
) : AutoCloseable {

    // The open moment's start snapshot, or null when no moment is open.
    private val open = AtomicReference<VitalsSnapshot?>()

    private val focalMomentStartHandler = EventHandler<FocalMomentStart> { onFocalMomentStart() }
    private val focalMomentEndHandler = EventHandler(::onFocalMomentEnd)

    /**
     * Starts handling focal moment start and end events. An end is written ahead of anything registered later at a higher order,
     * such as the recorder of the `focal-moment` span, which reads what was written.
     */
    fun subscribe() {
        eventBus.addHandler(FocalMomentStart.KEY, START_ORDER, focalMomentStartHandler)
        eventBus.addHandler(FocalMomentEnd.KEY, focalMomentEndHandler)
    }

    /**
     * Stops handling focal moment events, releasing the open moment's snapshot.
     */
    override fun close() {
        eventBus.removeHandler(FocalMomentStart.KEY, focalMomentStartHandler)
        eventBus.removeHandler(FocalMomentEnd.KEY, focalMomentEndHandler)
        open.getAndSet(null)?.let(collector::release)
    }

    @WorkerThread
    private fun onFocalMomentStart() {
        // moments never overlap, so one still held lost its end: its stamps would otherwise be held until evicted
        open.getAndSet(collector.snapshot())?.let(collector::release)
    }

    @WorkerThread
    private fun onFocalMomentEnd(end: FocalMomentEnd) {
        val start = open.getAndSet(null) ?: return
        if (end.reported) {
            writePeriodVitals(collector.totalsSince(start), end::setAttribute)
        } else {
            collector.release(start)
        }
    }

    private companion object {
        // ahead of the captures, which sample the moment's own values on its start
        const val START_ORDER = EventBus.DEFAULT_ORDER - 1
    }
}
