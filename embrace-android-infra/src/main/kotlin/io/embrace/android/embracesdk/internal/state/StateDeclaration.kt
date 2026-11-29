package io.embrace.android.embracesdk.internal.state

/**
 * Declared once by a state's data source when capture starts: the state's name, its limit on changes per session part, and the
 * attribute keys a change may carry.
 *
 * Updates carry their declaration, and the recorder discards any update whose declaration is not the one it accepted for that name.
 */
class StateDeclaration private constructor(
    val name: String,
    val limit: Int,
    val keys: List<String>,
    internal val hostedReceiver: HostedStateReceiver?,
) {
    override fun toString(): String = "StateDeclaration($name, limit=$limit, keys=$keys)"

    companion object {

        /**
         * Maximum number of attribute keys kept. An event carries at most ten attributes and the SDK sets three of them.
         */
        const val MAX_KEYS: Int = 7

        /**
         * Makes a declaration, keeping at most [MAX_KEYS] keys and none that is reserved, and taking a limit below 0 as 0. The name
         * is not validated here: the recorder refuses and counts invalid names.
         */
        fun create(
            name: String,
            limit: Int,
            keys: List<String> = emptyList(),
            hostedReceiver: HostedStateReceiver? = null,
        ): StateDeclaration {
            val kept = keys.asSequence()
                .filterNot(::isReservedKey)
                .distinct()
                .take(MAX_KEYS)
                .toList()
            return StateDeclaration(name, limit.coerceAtLeast(0), kept, hostedReceiver)
        }

        /**
         * Keys under `emb.app.state.` or `emb.state.`, or either prefix alone, are reserved for attributes the SDK writes itself.
         */
        fun isReservedKey(key: String): Boolean =
            key == APP_STATE_STEM ||
                key == V1_STATE_STEM ||
                key.startsWith("$APP_STATE_STEM.") ||
                key.startsWith("$V1_STATE_STEM.")

        /**
         * A valid name is 1 to 100 characters: lower case letters a to z, digits and hyphens.
         */
        fun isValidName(name: String): Boolean =
            name.length in 1..MAX_NAME_LENGTH && name.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }

        const val MAX_NAME_LENGTH: Int = 100
        private const val APP_STATE_STEM = "emb.app.state"
        private const val V1_STATE_STEM = "emb.state"
    }
}

/**
 * Receives a state value reported by a hosted SDK and judges it the same way as the data source's own reports.
 */
fun interface HostedStateReceiver {
    fun onHostedReport(value: String, timeMs: Long)
}
