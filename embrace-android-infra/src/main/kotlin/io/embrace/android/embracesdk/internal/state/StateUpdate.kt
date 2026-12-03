package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * A state value emitted by its data source after the data source has classified it as a change, or
 * to carry a count of changes it missed.
 *
 * [timestampMs] is the effective time supplied by the reporter and may predate the call. [attributes]
 * describe the previous value and keep the data source's ordering. [droppedChanges] is how many changes the
 * instrumentation knows it did not pass on since its last update.
 */
class StateUpdate(
    val declaration: StateDeclaration,
    val value: String,
    val generated: Boolean,
    val timestampMs: Long,
    val attributes: Map<String, String>,
    val droppedChanges: Int,
) {
    companion object {
        val KEY: EventKey<StateUpdate> = EventKey()
    }
}
