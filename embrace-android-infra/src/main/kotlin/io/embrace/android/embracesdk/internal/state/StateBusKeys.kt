package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * Event bus channels carrying state declarations and updates from data sources to the recorder.
 */
object StateBusKeys {
    val DECLARATION: EventKey<StateDeclaration> = EventKey()
    val UPDATE: EventKey<StateUpdate> = EventKey()
}
