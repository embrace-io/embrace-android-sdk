package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * What a data source says once about the state it reports. A state exists only once its declaration has been accepted, and every
 * update refers back to the instance that was accepted, so nothing else can report into the state.
 */
class StateDeclaration(
    /**
     * The state's name, which is the last segment of every attribute key written for it.
     */
    val name: String,

    /**
     * How many changes of this state one session part will list.
     */
    val maxChangesInPart: Int,

    /**
     * The only attribute keys a change of this state may carry.
     */
    val attributeKeys: List<String> = emptyList(),
) {
    companion object {
        val KEY: EventKey<StateDeclaration> = EventKey()

        const val DEFAULT_MAX_CHANGES_IN_PART: Int = 100
    }
}
