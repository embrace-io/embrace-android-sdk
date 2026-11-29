package io.embrace.android.embracesdk.internal.state

/**
 * Every state's value at one moment, with that moment's sequence number, in the order the states were first reported.
 *
 * A snapshot is immutable, so logs and spans read it without a lock. Its packed and plain forms are built lazily on first use and
 * then shared.
 */
class StateSnapshot internal constructor(
    val seq: Long,
    private val names: Array<String>,
    private val values: Array<StateValue>,
) {
    val size: Int get() = names.size

    fun isEmpty(): Boolean = names.isEmpty()

    fun nameAt(index: Int): String = names[index]

    fun valueAt(index: Int): StateValue = values[index]

    fun valueOf(name: String): StateValue? {
        val index = names.indexOf(name)
        return if (index < 0) null else values[index]
    }

    /**
     * The packed form carried in the payload: `name=value` for each state, joined by `;`, or `name~value` for an SDK-generated value.
     * `;`, `=`, `~` and `\` inside a name or value are escaped with a leading `\`.
     */
    val packed: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        buildString {
            for (i in names.indices) {
                if (i > 0) append(';')
                appendEscaped(names[i])
                append(if (values[i].system) '~' else '=')
                appendEscaped(values[i].text)
            }
        }
    }

    /**
     * The plain form given to the app's exporters: `emb.app.state.value.<name>` for each state, plus
     * `emb.app.state.value_type.<name>` set to `system` for an SDK-generated value.
     */
    val plain: Map<String, String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        LinkedHashMap<String, String>(names.size * 2).also { map ->
            for (i in names.indices) {
                map[StateNames.VALUE_PREFIX + names[i]] = values[i].text
                if (values[i].system) {
                    map[StateNames.VALUE_TYPE_PREFIX + names[i]] = StateNames.SYSTEM
                }
            }
        }
    }

    /**
     * A copy of this snapshot with [name] set to [value] and numbered [newSeq]. A new name is appended last.
     */
    internal fun with(name: String, value: StateValue, newSeq: Long): StateSnapshot {
        val index = names.indexOf(name)
        return if (index >= 0) {
            val copy = values.copyOf()
            copy[index] = value
            StateSnapshot(newSeq, names, copy)
        } else {
            StateSnapshot(newSeq, names + name, values + value)
        }
    }

    companion object {
        val EMPTY: StateSnapshot = StateSnapshot(0, emptyArray(), emptyArray())

        /**
         * Builds a snapshot from [entries] in order, as the journal reader does from a part's opening record.
         */
        fun of(seq: Long, entries: List<Pair<String, StateValue>>): StateSnapshot =
            StateSnapshot(seq, entries.map { it.first }.toTypedArray(), entries.map { it.second }.toTypedArray())
    }
}

private fun StringBuilder.appendEscaped(text: String) {
    for (c in text) {
        if (c in ESCAPED) append('\\')
        append(c)
    }
}

/** Characters escaped with a leading `\` in the packed form. */
private const val ESCAPED = ";=~\\"
