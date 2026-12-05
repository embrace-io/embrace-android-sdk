package io.embrace.android.embracesdk.internal.state.fakes

import io.embrace.android.embracesdk.internal.state.replay.PendingStateEvent
import io.embrace.android.embracesdk.internal.state.replay.StateReplay
import java.util.concurrent.CopyOnWriteArrayList

internal class FakeStateReplay : StateReplay {

    val changes = CopyOnWriteArrayList<PendingStateEvent.Change>()
    val partStarts = CopyOnWriteArrayList<PendingStateEvent.PartStart>()

    var takesChanges = true
    var changeFailure: Throwable? = null
    var partStartFailure: Throwable? = null

    override fun onChange(event: PendingStateEvent.Change): Boolean {
        changeFailure?.let { throw it }
        if (!takesChanges) {
            return false
        }
        changes.add(event)
        return true
    }

    override fun onPartStart(event: PendingStateEvent.PartStart) {
        partStartFailure?.let { throw it }
        partStarts.add(event)
    }
}
