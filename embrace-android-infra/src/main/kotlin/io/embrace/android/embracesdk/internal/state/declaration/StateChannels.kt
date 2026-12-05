package io.embrace.android.embracesdk.internal.state.declaration

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * The event bus channels a state's data source reaches the recorder on.
 */
object StateChannels {

    /** Channel for a data source's one-time declaration, posted before its first update. */
    val DECLARATIONS: EventKey<StateDeclaration> = EventKey()

    /** Where a data source emits each update of its state. */
    val UPDATES: EventKey<StateUpdate> = EventKey()
}
