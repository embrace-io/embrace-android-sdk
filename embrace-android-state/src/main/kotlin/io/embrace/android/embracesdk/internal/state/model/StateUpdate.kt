package io.embrace.android.embracesdk.internal.state.model

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * A single value report for a state, made by its declaring data source.
 *
 * @param timestampMs when the value took effect, by the SDK's clock
 * @param attributes what is known of the value being left, ordered as its data source gathered it
 * @param reportedDrops the count of changes its instrumentation missed since the last update
 */
class StateUpdate(
    val declaration: StateDeclaration,
    val value: StateValue,
    val timestampMs: Long,
    val attributes: Map<String, String>,
    val reportedDrops: Int,
) {
    companion object {
        val KEY: EventKey<StateUpdate> = EventKey()
    }
}
