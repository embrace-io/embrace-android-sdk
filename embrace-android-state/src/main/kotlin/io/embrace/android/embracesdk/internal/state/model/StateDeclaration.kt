package io.embrace.android.embracesdk.internal.state.model

import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.utils.PropertyUtils
import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * What a data source says of its state, once: its name, its per-part cap on listed changes, and the
 * whitelist of attribute keys for its changes. Updates are matched to the declaration by identity, so that only the data
 * source holding it can report the state.
 *
 * @param hostedReports where a hosted SDK's reports for this state go, or null if the state takes none
 */
class StateDeclaration(
    val name: String,
    changeLimit: Int,
    attributeKeys: List<String>,
    val hostedReports: HostedStateReceiver?,
) {
    val changeLimit: Int = changeLimit.coerceAtLeast(0)

    /**
     * The keys a change may carry, each cut to [MAX_ATTRIBUTE_KEY_LENGTH].
     */
    val attributeKeys: List<String> = keep(attributeKeys)

    val hasValidName: Boolean = name.length in 1..MAX_NAME_LENGTH && name.all(::isNameCharacter)

    private fun keep(declared: List<String>): List<String> {
        val kept = ArrayList<String>(MAX_ATTRIBUTE_KEYS)
        for (key in declared) {
            if (kept.size == MAX_ATTRIBUTE_KEYS) {
                break
            }
            if (key.isNotBlank() && !isReserved(key)) {
                val cut = cutAttributeKey(key)
                if (cut !in kept) {
                    kept.add(cut)
                }
            }
        }
        return kept
    }

    private fun isNameCharacter(character: Char): Boolean =
        character in 'a'..'z' || character in '0'..'9' || character == '-'

    companion object {
        val KEY: EventKey<StateDeclaration> = EventKey()

        const val MAX_NAME_LENGTH: Int = 100
        const val MAX_ATTRIBUTE_KEYS: Int = 7
        const val MAX_ATTRIBUTE_KEY_LENGTH: Int = 1000

        fun cutAttributeKey(key: String): String = PropertyUtils.truncate(key, MAX_ATTRIBUTE_KEY_LENGTH)

        /**
         * Whether [key] belongs to state capture, so that nothing else may write it.
         */
        fun isReserved(key: String): Boolean =
            key.startsWith(StateAttributes.STEM) || key.startsWith(StateAttributes.LEGACY_STEM) ||
                key == StateAttributes.STEM.dropLast(1) || key == StateAttributes.LEGACY_STEM.dropLast(1)
    }
}
