package io.embrace.android.embracesdk.internal.state

/**
 * A point-in-time copy of all state values, tagged with the sequence number of the change that produced it. A snapshot is never
 * changed once made, so it can be read from any thread. Its two written forms are built on first use and then shared by every
 * reader of the same snapshot. Two readers that race for the first use may each build them, so that no log waits on another.
 */
class StateSnapshot(
    val seq: Long,
    val entries: List<StateEntry>,
    val recordedAtMs: Long,
) {

    /**
     * The text added to Embrace's own payload. Pairs look like `name=value` and are separated by `;`; a generated value uses `~`
     * instead of `=`.
     */
    val packed: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val builder = StringBuilder()
        entries.forEachIndexed { index, entry ->
            if (index > 0) {
                builder.append(';')
            }
            appendEscaped(builder, entry.name)
            builder.append(if (entry.generated) '~' else '=')
            appendEscaped(builder, entry.value)
        }
        builder.toString()
    }

    /**
     * The attributes an app's exporter receives, in write order: for each state, a value type entry if the SDK generated the
     * value, followed by the value.
     */
    val plain: List<Pair<String, String>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val attributes = ArrayList<Pair<String, String>>(entries.size * 2)
        entries.forEach { entry ->
            if (entry.generated) {
                attributes.add(StateAttributeKeys.VALUE_TYPE_PREFIX + entry.name to StateAttributeKeys.SYSTEM_VALUE_TYPE)
            }
            attributes.add(StateAttributeKeys.VALUE_PREFIX + entry.name to entry.value)
        }
        attributes
    }

    /**
     * The entry of the state named [name], or null if that state has no value in this snapshot.
     */
    fun entry(name: String): StateEntry? = entries.firstOrNull { it.name == name }

    private fun appendEscaped(builder: StringBuilder, text: String) {
        text.forEach { char ->
            if (char in ESCAPED_CHARACTERS) {
                builder.append('\\')
            }
            builder.append(char)
        }
    }

    companion object {
        private const val ESCAPED_CHARACTERS = ";=~\\"

        /**
         * The snapshot that holds before any state has a value.
         */
        val EMPTY: StateSnapshot = StateSnapshot(0, emptyList(), Long.MIN_VALUE)
    }
}
