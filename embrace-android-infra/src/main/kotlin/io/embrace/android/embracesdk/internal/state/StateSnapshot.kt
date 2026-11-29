package io.embrace.android.embracesdk.internal.state

/**
 * An immutable view of all state values at a single point, tagged with that point's sequence number. Since it never
 * changes, all reads from one snapshot are mutually consistent and need no locking from any thread.
 *
 * States are held in the order they first got a value.
 */
class StateSnapshot private constructor(
    /**
     * Sequence number of the latest change reflected in this snapshot; 0 if no state has been given a value yet.
     */
    val seq: Long,
    private val keys: Array<StateKeys>,
    private val values: Array<StateValue>,
) {

    @Volatile
    private var packedForm: String? = null

    /**
     * How many states have a value.
     */
    val size: Int get() = keys.size

    fun isEmpty(): Boolean = keys.isEmpty()

    fun name(index: Int): String = keys[index].name

    fun keys(index: Int): StateKeys = keys[index]

    fun value(index: Int): StateValue = values[index]

    fun indexOf(name: String): Int {
        for (i in keys.indices) {
            if (keys[i].name == name) {
                return i
            }
        }
        return -1
    }

    fun valueOf(name: String): StateValue? {
        val index = indexOf(name)
        return if (index >= 0) values[index] else null
    }

    /**
     * All state values encoded as one string: `name=value` entries joined by `;`, with a generated value written
     * `name~value`. It is computed lazily on first access and reused by later reads.
     */
    val packed: String
        get() = packedForm ?: buildPacked().also { packedForm = it }

    /**
     * A copy of this snapshot numbered [seq] in which the state [name] holds [value].
     */
    fun with(seq: Long, name: String, value: StateValue): StateSnapshot {
        val index = indexOf(name)
        return if (index >= 0) {
            val copy = values.copyOf()
            copy[index] = value
            StateSnapshot(seq, keys, copy)
        } else {
            StateSnapshot(seq, keys + StateKeys(name), values + value)
        }
    }

    private fun buildPacked(): String {
        val builder = StringBuilder()
        for (i in keys.indices) {
            if (i > 0) {
                builder.append(SEPARATOR)
            }
            val value = values[i]
            builder.appendEscaped(keys[i].name)
            builder.append(if (value.generated) GENERATED_ASSIGN else ASSIGN)
            builder.appendEscaped(value.text)
        }
        return builder.toString()
    }

    private fun StringBuilder.appendEscaped(text: String) {
        for (char in text) {
            if (char in ESCAPED) {
                append(ESCAPE)
            }
            append(char)
        }
    }

    companion object {
        private const val SEPARATOR = ';'
        private const val ASSIGN = '='
        private const val GENERATED_ASSIGN = '~'
        private const val ESCAPE = '\\'
        private const val ESCAPED = ";=~\\"

        /**
         * The empty snapshot, used while no state holds a value.
         */
        val EMPTY: StateSnapshot = StateSnapshot(0L, emptyArray(), emptyArray())

        /**
         * A snapshot numbered [seq] holding [values], in their iteration order.
         */
        fun of(seq: Long, values: List<Pair<String, StateValue>>): StateSnapshot =
            StateSnapshot(
                seq,
                Array(values.size) { StateKeys(values[it].first) },
                Array(values.size) { values[it].second },
            )
    }
}
