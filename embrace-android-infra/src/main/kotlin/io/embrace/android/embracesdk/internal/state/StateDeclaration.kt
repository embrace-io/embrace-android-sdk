package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.PropertyUtils
import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * What a data source says of its state, once: the state's [name], how many of its changes a session part may list,
 * and the attribute keys allowed on its changes. Identity is by instance: only updates that carry the
 * accepted instance are recorded.
 *
 * [hostedReports] is non-null only for a state that accepts values from a hosted SDK. Carrying it here makes the
 * receiver reachable as soon as the declaration is.
 */
class StateDeclaration(
    val name: String,
    changeLimit: Int,
    attributeKeys: List<String>,
    val hostedReports: HostedStateReportReceiver?,
) {
    val changeLimit: Int = changeLimit.coerceAtLeast(0)

    /**
     * The keys kept from those declared, each cut to its length limit. Reserved keys and repeats are left out before
     * the count, so that neither can take the place of a usable key.
     */
    val attributeKeys: List<String> = attributeKeys
        .asSequence()
        // judged before the cut, which would end a long run of spaces in a mark that is not blank
        .filterNot { it.isBlank() }
        .map { PropertyUtils.truncate(it, StateLimits.MAX_ATTRIBUTE_KEY_LENGTH) }
        .filterNot(::isReserved)
        .distinct()
        .take(StateLimits.MAX_ATTRIBUTE_KEYS)
        .toList()

    /** Built once here because every log an app's receiver gets writes them. */
    val valueKey: String = StateAttributes.VALUE_PREFIX + name
    val valueTypeKey: String = StateAttributes.VALUE_TYPE_PREFIX + name

    private fun isReserved(key: String): Boolean = RESERVED_STEMS.any { stem ->
        key.startsWith(stem) || key == stem.dropLast(1)
    }

    companion object {
        val KEY: EventKey<StateDeclaration> = EventKey()

        private val RESERVED_STEMS = listOf(StateAttributes.STEM, StateAttributes.LEGACY_STEM)
    }
}
