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
 * Writes the vitals of each reported focal moment on its [FocalMomentEnd], the same vitals that a screen gets.
 */
internal class FocalMomentVitalsWriter(
    // Focal moment start and end events are handled from it once subscribed.
    private val eventBus: EventBus,
    private val collector: VitalsCollector,
) : AutoCloseable {

    // The open moment's start snapshot, or null when none is open. Atomic because close may run off the Vitals thread, so that an
    // end or close releases it, but never both.
    private val open = AtomicReference<VitalsSnapshot?>()

    private val focalMomentStartHandler = EventHandler<FocalMomentStart> { onFocalMomentStart() }
    private val focalMomentEndHandler = EventHandler(::onFocalMomentEnd)

    /**
     * Starts handling focal moment start and end events.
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
        open.getAndSet(null)?.let { oldSnapshot ->
            collector.release(oldSnapshot)
        }
    }

    @WorkerThread
    private fun onFocalMomentStart() {
        // a snapshot still held is from a moment whose end never arrived, so release it rather than leave its stamps held until
        // they're evicted
        open.getAndSet(collector.snapshot())?.let { oldSnapshot ->
            collector.release(oldSnapshot)
        }
    }

    @WorkerThread
    private fun onFocalMomentEnd(end: FocalMomentEnd) {
        val start = open.getAndSet(null) ?: return
        if (end.reported) {
            writePeriodVitals(collector.totalsSince(start)) { key, value -> end.setAttribute(key, value) }
        } else {
            collector.release(start)
        }
    }

    private companion object {
        // before the captures, so the snapshot is taken before they report the moment's dispatch delay
        const val START_ORDER = EventBus.DEFAULT_ORDER - 1
    }
}
