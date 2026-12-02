package io.embrace.android.embracesdk.internal.vitals.fake

import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTracker

/**
 * Records the marks and back-dates a capture makes on the open focal moment.
 */
internal class FakeFocalMomentTracker(
    override val idleThresholdMs: Long = FocalMomentTracker.DEFAULT_IDLE_THRESHOLD_MS,
    override val heldIdleThresholdMs: Long = FocalMomentTracker.DEFAULT_HELD_IDLE_THRESHOLD_MS,
) : FocalMomentTracker {
    var marks = 0
    val backdates = mutableListOf<Long>()

    override fun markForReport() {
        marks++
    }

    override fun backdateTo(startNanos: Long) {
        backdates += startNanos
    }
}
