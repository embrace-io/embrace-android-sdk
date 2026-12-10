package io.embrace.android.embracesdk.internal.state.replay

/**
 * Makes events of the journal's records for the app's own receivers. Both calls are made under the recorder's lock,
 * so they only queue.
 */
interface StateReplay {

    /**
     * @return false if the event was left out because too many already wait
     */
    fun onChange(event: PendingStateEvent.Change): Boolean

    fun onPartStart(event: PendingStateEvent.PartStart)
}
