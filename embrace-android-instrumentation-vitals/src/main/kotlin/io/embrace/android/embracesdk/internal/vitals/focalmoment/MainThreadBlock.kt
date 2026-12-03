package io.embrace.android.embracesdk.internal.vitals.focalmoment

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * The main thread was blocked for [durationMs] during an open focal moment. Emitted by the [FocalMomentTrackerImpl] on the Vitals thread,
 * only while a moment is open and only when interaction responsiveness is captured, as its probe is what detects blocks.
 */
internal data class MainThreadBlock(
    val durationMs: Long,
) {
    companion object {
        val KEY: EventKey<MainThreadBlock> = EventKey()
    }
}
