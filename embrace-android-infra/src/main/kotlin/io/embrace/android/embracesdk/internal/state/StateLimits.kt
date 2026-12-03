package io.embrace.android.embracesdk.internal.state

/**
 * The fixed sizes state capture works within. A state's own limit on changes is not here: its data source declares it.
 */
object StateLimits {

    /** Characters a state's value, or a change attribute's value, keeps. Longer text is cut. */
    const val MAX_VALUE_LENGTH: Int = 2000

    /** Characters a change attribute's key keeps. Longer text is cut. */
    const val MAX_ATTRIBUTE_KEY_LENGTH: Int = 1000

    /** Attribute keys one state may declare: what a span event holds, less the three the SDK writes on each change. */
    const val MAX_ATTRIBUTE_KEYS: Int = 7

    /** Changes one session part lists across every state. */
    const val GLOBAL_CHANGE_LIMIT: Int = 10_000

    /** The limit a state declares unless it is a named exception. */
    const val DEFAULT_CHANGE_LIMIT: Int = 100

    /** Snapshots kept to place a time that is not now. */
    const val WINDOW_SIZE: Int = 64

    /** Events that may wait to be handed to the app's log receivers before a change's event is left out. */
    const val MAX_WAITING_EVENTS: Int = 1000

    const val MAX_NAME_LENGTH: Int = 100
}
