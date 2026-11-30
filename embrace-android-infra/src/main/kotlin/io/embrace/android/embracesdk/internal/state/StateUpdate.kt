package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * A value reported by a state's own data source, as it travels on the event bus.
 */
class StateUpdate(
    val declaration: StateDeclaration,

    /**
     * The value, already cut to the length limit.
     */
    val value: String,

    /**
     * Whether the SDK made the value up and it could be mistaken for one supplied by the app.
     */
    val generated: Boolean,

    /**
     * SDK clock time at which the value took effect, which may precede the call that reports it.
     */
    val timeMs: Long,

    /**
     * Attributes describing the outgoing value, under keys from the state's declaration.
     */
    val attributes: Map<String, String> = emptyMap(),

    /**
     * How many changes the instrumentation knows it did not report since its previous update.
     */
    val droppedChanges: Int = 0,
) {
    companion object {
        val KEY: EventKey<StateUpdate> = EventKey()
    }
}
