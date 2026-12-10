package io.embrace.android.embracesdk.internal.state.recorder

import io.embrace.android.embracesdk.internal.state.model.StateDeclaration
import io.embrace.android.embracesdk.internal.state.model.StateKeys

/**
 * What the recorder keeps for one declared state. Every field is read and written under the recorder's lock.
 */
internal class DeclaredState(val declaration: StateDeclaration) {
    val keys: StateKeys = StateKeys(declaration.name)

    /**
     * Where the state's value is in a snapshot, or [NO_VALUE] until its first.
     */
    var index: Int = NO_VALUE

    var listedChanges: Int = 0
    var refusedChanges: Int = 0
    var reportedDrops: Int = 0
    var changesWithNoPart: Int = 0
    var ownLimitRefused: Boolean = false
    var lastSequenceInPart: Long = 0

    fun resetPartTallies() {
        listedChanges = 0
        refusedChanges = 0
        reportedDrops = 0
        ownLimitRefused = false
        lastSequenceInPart = 0
    }

    companion object {
        const val NO_VALUE: Int = -1
    }
}
