package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * The event bus channels state data sources publish on.
 */
object StateChannels {

    /**
     * Carries each data source's declaration of its state.
     */
    @JvmField
    val DECLARATION: EventKey<StateDeclaration> = EventKey()

    /**
     * Carries each update of a declared state.
     */
    @JvmField
    val UPDATE: EventKey<StateUpdate> = EventKey()
}
