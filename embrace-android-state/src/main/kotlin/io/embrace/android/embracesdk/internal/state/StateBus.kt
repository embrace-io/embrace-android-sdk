package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * The two event bus channels a state's data source talks to the recorder on.
 */
object StateBus {

    /** A data source announcing the state it owns. */
    val DECLARATION: EventKey<StateDeclaration> = EventKey()

    /** A data source reporting a change of its state, or a count of changes it missed. */
    val UPDATE: EventKey<StateUpdate> = EventKey()
}

/**
 * One report from a data source. [declaration] must be the object the data source declared its state with.
 *
 * @param timeMs when the value took effect, on the SDK's clock
 * @param attributes what is known of the value being left; empty when [droppedCount] is above zero
 * @param droppedCount changes the instrumentation missed since its previous update
 */
class StateUpdate(
    val declaration: StateDeclaration,
    val value: StateValue,
    val timeMs: Long,
    val attributes: Map<String, String> = emptyMap(),
    val droppedCount: Int = 0,
)
