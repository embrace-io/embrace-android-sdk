package io.embrace.android.embracesdk.internal.state.capture

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * A data source's report of its state's value, emitted on the event bus under the data source's lock. [value] has already been
 * cut. [attributes] belong to the previous value, not the new one, and are empty when [drops] is above zero. [drops] counts changes
 * the data source dropped since its last update.
 */
class StateUpdate(
    val declaration: StateDeclaration,
    val value: String,
    val generated: Boolean,
    val timeMs: Long,
    val attributes: Map<String, String>,
    val drops: Int,
) {
    companion object {
        val KEY: EventKey<StateUpdate> = EventKey()
    }
}
