package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.instrumentation.thread.blockage.ThreadBlockageEvent
import io.embrace.android.embracesdk.internal.instrumentation.thread.blockage.ThreadBlockageListener

internal class FakeThreadBlockageListener : ThreadBlockageListener {
    var intervalCount: Int = 0
    val events: MutableList<Pair<ThreadBlockageEvent, Long>> = mutableListOf()

    override fun onThreadBlockageEvent(
        event: ThreadBlockageEvent,
        timestamp: Long,
    ) {
        events.add(event to timestamp)
        if (event == ThreadBlockageEvent.BlockedInterval) {
            intervalCount++
        }
    }
}
