package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * A report of a state's value, emitted by its data source on [StateChannels.UPDATES] when the value changed or when transitions
 * were dropped.
 *
 * @param declaration the data source's declaration, which lets the recorder reject updates from any other emitter
 * @param value the truncated value and whether the SDK generated it
 * @param timeMs when the value took effect, as given by the reporter, on the SDK's clock
 * @param attributes attributes of the value being replaced, limited to the declared keys
 * @param droppedCount number of transitions dropped since the last update. Dropped transitions get no sequence number
 */
class StateUpdate(
    val declaration: StateDeclaration,
    val value: StateValue,
    val timeMs: Long,
    val attributes: Map<String, String> = emptyMap(),
    val droppedCount: Int = 0,
)

/**
 * Event bus channels that carry state from data sources to the recorder.
 */
object StateChannels {
    val DECLARATIONS: EventKey<StateDeclaration> = EventKey()
    val UPDATES: EventKey<StateUpdate> = EventKey()
}
