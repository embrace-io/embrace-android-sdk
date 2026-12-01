package io.embrace.android.embracesdk.internal.state

/**
 * What a data source says about the one state it owns, once, when its capture starts.
 *
 * The recorder accepts updates only when they carry the very declaration object it accepted for a name, so a declaration also
 * works as the capability to report that state.
 *
 * @param hostedReceiver set when the data source accepts reports from a hosted SDK
 */
class StateDeclaration(
    val name: String,
    limit: Int,
    attributeKeys: List<String>,
    val hostedReceiver: HostedStateReceiver? = null,
) {
    /** The declared per-part limit, never below zero. */
    val limit: Int = if (limit < 0) 0 else limit

    /** The keys a change of this state may carry, after reserved and repeated keys were left out and at most seven kept. */
    val attributeKeys: List<String> = normalizeKeys(attributeKeys)

    companion object {
        const val MAX_ATTRIBUTE_KEYS: Int = 7
        const val MAX_NAME_LENGTH: Int = 100

        private val reservedStems = listOf("emb.app.state", "emb.state")

        fun isValidName(name: String): Boolean =
            name.length in 1..MAX_NAME_LENGTH && name.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }

        fun isReservedKey(key: String): Boolean = reservedStems.any { stem -> key == stem || key.startsWith("$stem.") }

        internal fun normalizeKeys(keys: List<String>): List<String> {
            val kept = LinkedHashSet<String>()
            for (raw in keys) {
                val key = StateText.cutKey(raw)
                if (isReservedKey(key)) {
                    continue
                }
                kept.add(key)
            }
            return kept.take(MAX_ATTRIBUTE_KEYS)
        }
    }
}

/**
 * The data source side of a hosted SDK's report: it judges the text as its own update.
 */
fun interface HostedStateReceiver {
    fun onHostedReport(value: String, timestampMs: Long): HostedReportResult
}

enum class HostedReportResult {
    ACCEPTED,
    TIME_OUT_OF_RANGE,
    VALUE_NOT_ACCEPTED,
}
