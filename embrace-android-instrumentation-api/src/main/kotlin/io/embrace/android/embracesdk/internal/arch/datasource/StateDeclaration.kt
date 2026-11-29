package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * Emitted once by a state's data source when capture starts. It carries the state's name, its per-session-part change
 * limit, and the extra keys its changes are allowed to carry. Only a [StateDataSource] can create one.
 */
class StateDeclaration internal constructor(
    val name: String,
    val maxChangesInPart: Int,
    val attributeKeys: List<String>,
) {
    companion object {

        /**
         * The channel a declaration is emitted on, before the state's first [StateUpdate].
         */
        val KEY: EventKey<StateDeclaration> = EventKey()
    }
}
