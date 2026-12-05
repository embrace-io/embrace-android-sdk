package io.embrace.android.embracesdk.internal.state

/**
 * The fixed bounds of state capture.
 */
object StateLimits {

    /** The longest text a state's value or a change's attribute value keeps, in characters. */
    const val MAX_VALUE_LENGTH: Int = 2000

    /** The longest key a change's attribute keeps, in characters. */
    const val MAX_KEY_LENGTH: Int = 1000

    /** The most attribute keys a state can declare for its changes. */
    const val MAX_DECLARED_KEYS: Int = 7

    /** The longest name a state can have, in characters. */
    const val MAX_NAME_LENGTH: Int = 100

    /** The changes of one state a session part lists unless its data source declares otherwise. */
    const val DEFAULT_CHANGE_LIMIT: Int = 100

    /** Global cap on change events per session part, summed over all states. */
    const val GLOBAL_CHANGE_LIMIT: Int = 10_000

    /** Snapshots retained so a past timestamp can be resolved to a sequence number. */
    const val WINDOW_SIZE: Int = 64

    /** The most events that wait to be emitted for an app's own exporters. */
    const val MAX_WAITING_EVENTS: Int = 1000
}
