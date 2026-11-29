package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * A report that a declared state changed to a new value. Only a [StateDataSource] can construct one, so the state's
 * recorder only ever hears about a state from its owning data source.
 */
class StateUpdate internal constructor(

    /**
     * The declaration of the data source that made this update, which says whose update it is where two data sources
     * were given one name.
     */
    val declaration: StateDeclaration,

    /**
     * The value the state took, already cut to the length a value keeps.
     */
    val value: StateValue,

    /**
     * When the value took effect, as whatever reported it said, which can be earlier than this update.
     */
    val timeMs: Long,

    /**
     * What is known of the value being left.
     */
    val attributes: Map<String, String>,

    /**
     * How many changes the state's instrumentation knows it never passed on since its last update. An update that carries
     * a count may repeat the value the state holds.
     */
    val droppedChanges: Int,
) {
    val name: String get() = declaration.name

    companion object {

        /**
         * The channel an update is emitted on, on the thread that reported it.
         */
        val KEY: EventKey<StateUpdate> = EventKey()
    }
}
