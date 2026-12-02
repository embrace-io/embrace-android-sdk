package io.embrace.android.embracesdk.internal.state.capture

import io.embrace.android.embracesdk.internal.state.StateText
import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * What a data source states about its state once, before the state's first value: its name, how many changes of it a session
 * part lists, the attribute keys a change may carry, and whether it takes reports from outside the SDK.
 *
 * The keys and the limit are normalized as the declaration is made. The recorder judges the name.
 */
class StateDeclaration(
    val name: String,
    limit: Int,
    keys: List<String>,
    val hostedReceiver: HostedStateReceiver? = null,
) {

    val limit: Int = limit.coerceAtLeast(0)

    val keys: List<String> = keys
        .filterNot(::isUnderReservedStem)
        .map(StateText::cutKey)
        .distinct()
        .take(MAX_KEYS)

    /**
     * Whether [name] is one the recorder may accept.
     */
    val hasValidName: Boolean
        get() = name.length in 1..MAX_NAME_LENGTH && name.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }

    private fun isUnderReservedStem(key: String): Boolean = RESERVED_STEMS.any { stem ->
        key == stem || key == "$stem." || key.startsWith("$stem.")
    }

    companion object {
        const val MAX_KEYS: Int = 7
        const val MAX_NAME_LENGTH: Int = 100
        private val RESERVED_STEMS = listOf("emb.app.state", "emb.state")

        val KEY: EventKey<StateDeclaration> = EventKey()
    }
}
