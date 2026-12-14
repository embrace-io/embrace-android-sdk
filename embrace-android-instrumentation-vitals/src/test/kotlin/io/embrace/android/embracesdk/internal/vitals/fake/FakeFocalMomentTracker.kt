package io.embrace.android.embracesdk.internal.vitals.fake

import io.embrace.android.embracesdk.internal.vitals.focalmoment.FocalMomentTracker

/**
 * Records the marks and back-dates a capture makes on the open focal moment. Like the real tracker, it ignores both while no
 * moment is [open].
 */
internal class FakeFocalMomentTracker : FocalMomentTracker {
    var open = true
    var marks = 0
    val backdates = mutableListOf<Long>()

    override fun markForReport() {
        if (open) {
            marks++
        }
    }

    override fun backdateTo(startNanos: Long) {
        if (open) {
            backdates += startNanos
        }
    }
}
