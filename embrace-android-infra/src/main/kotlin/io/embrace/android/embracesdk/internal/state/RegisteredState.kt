package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.state.journal.StateAttribute
import io.embrace.android.embracesdk.internal.state.journal.StateCloseEntry
import io.embrace.android.embracesdk.internal.utils.PropertyUtils

/**
 * What [StateRecorder] keeps for one declared state. Nothing here is synchronized: the recorder only touches it while holding
 * its one lock, and adding a lock here would break the ordering that lock gives.
 */
internal class RegisteredState(val declaration: StateDeclaration) {
    val name: String = declaration.name
    val limit: Int = declaration.changeLimit.coerceAtLeast(0)
    val attributeKeys: List<String> = limitedAttributeKeys(declaration.attributeKeys)

    var index = -1
    var notInSession = 0
    var listedInPart = 0
    var refusedInPart = 0
    var reportedDrops = 0
    var lastSequenceInPart = 0L
    var limitHit = false

    fun closeEntry(snapshot: StateSnapshot): StateCloseEntry {
        val refused = refusedInPart > 0
        return StateCloseEntry(
            name = name,
            refusedChanges = refusedInPart,
            reportedDrops = reportedDrops,
            limit = if (limitHit) limit else null,
            finalValue = if (refused && index >= 0) snapshot.valueAt(index) else null,
            finalSequence = if (refused) lastSequenceInPart else null,
        )
    }

    fun resetPartTally() {
        listedInPart = 0
        refusedInPart = 0
        reportedDrops = 0
        lastSequenceInPart = 0L
        limitHit = false
    }

    fun filterAttributes(attributes: Map<String, String>): List<StateAttribute> {
        if (attributes.isEmpty() || attributeKeys.isEmpty()) {
            return emptyList()
        }
        val kept = ArrayList<StateAttribute>(minOf(attributes.size, attributeKeys.size))
        for ((key, value) in attributes) {
            val limited = limitAttributeKey(key)
            if (limited in attributeKeys && kept.none { it.key == limited }) {
                kept.add(StateAttribute(limited, StateValue.limit(value)))
            }
        }
        return kept
    }

    // the refusal check is on the shortened key, and the cap counts only keys that pass it
    private fun limitedAttributeKeys(declared: List<String>): List<String> {
        val kept = ArrayList<String>(minOf(declared.size, StateDeclaration.MAX_ATTRIBUTE_KEYS))
        for (key in declared) {
            val limited = limitAttributeKey(key)
            if (!isRefusedAttributeKey(limited) && limited !in kept) {
                kept.add(limited)
                if (kept.size == StateDeclaration.MAX_ATTRIBUTE_KEYS) {
                    break
                }
            }
        }
        return kept
    }

    private fun limitAttributeKey(key: String): String = PropertyUtils.truncate(key, StateDeclaration.MAX_ATTRIBUTE_KEY_LENGTH)

    private fun isRefusedAttributeKey(key: String): Boolean =
        key.startsWith(StateKeys.PREFIX) || key.startsWith(StateKeys.LEGACY_PREFIX) || key == "emb.app.state" || key == "emb.state"
}
