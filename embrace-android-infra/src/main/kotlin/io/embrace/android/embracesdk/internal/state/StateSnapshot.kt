package io.embrace.android.embracesdk.internal.state

/**
 * Immutable view of every state's value as of a given sequence number (the latest change it reflects). Any thread can
 * read it without locking, and all values in it are mutually consistent.
 *
 * States keep the order in which they first received a value. Log stamp representations are built lazily and cached,
 * so logs between two changes reuse the same ones.
 */
class StateSnapshot private constructor(
    val seq: Long,
    private val keys: StateKeySet,
    private val values: Array<String>,
    private val generated: BooleanArray,
) {

    val size: Int
        get() = values.size

    fun isEmpty(): Boolean = values.isEmpty()

    fun name(index: Int): String = keys.names[index]

    fun value(index: Int): String = values[index]

    fun isGenerated(index: Int): Boolean = generated[index]

    fun indexOf(name: String): Int = keys.indexOf(name)

    /**
     * Whether the state at [index] holds [value], marked as generated or not as [isGenerated] says.
     */
    fun holds(index: Int, value: String, isGenerated: Boolean): Boolean =
        index in values.indices && values[index] == value && generated[index] == isGenerated

    @Volatile
    private var packedForm: String? = null

    @Volatile
    private var seqText: String? = null

    /**
     * Every value as one string: `name=value` joined by `;`, `name~value` for a generated value, with `;`, `=`, `~` and `\`
     * escaped by a backslash wherever they appear in names or values.
     */
    val packed: String
        get() = packedForm ?: buildPacked().also { packedForm = it }

    /**
     * The sequence number as text, as Embrace's payload carries it.
     */
    val seqAsText: String
        get() = seqText ?: seq.toString().also { seqText = it }

    /**
     * Writes one attribute for each state, through [sink], under [valuePrefix] keys and [typePrefix] keys for a generated
     * value. Only the two prefixes a span or a log uses are supported, so that the keys are built once for each set of
     * states and not for each write.
     */
    fun writeValues(start: Boolean, sink: (key: String, value: String) -> Unit) {
        val valueKeys = if (start) keys.valueKeys else keys.endValueKeys
        val typeKeys = if (start) keys.valueTypeKeys else keys.endValueTypeKeys
        for (i in values.indices) {
            sink(valueKeys[i], values[i])
            if (generated[i]) {
                sink(typeKeys[i], AppStateKeys.SYSTEM)
            }
        }
    }

    /**
     * Writes an attribute for each state whose value at [end] differs from its value here, as the values a span ends with.
     */
    fun writeEndValuesThatDiffer(end: StateSnapshot, sink: (key: String, value: String) -> Unit) {
        for (i in 0 until end.size) {
            val name = end.name(i)
            val here = indexOf(name)
            if (here < 0 || !holds(here, end.value(i), end.isGenerated(i))) {
                sink(end.keys.endValueKeys[i], end.value(i))
                if (end.isGenerated(i)) {
                    sink(end.keys.endValueTypeKeys[i], AppStateKeys.SYSTEM)
                }
            }
        }
    }

    /**
     * A copy with the state at [index] holding [value], numbered [newSeq].
     */
    fun withValueAt(newSeq: Long, index: Int, value: String, isGenerated: Boolean): StateSnapshot {
        val newValues = values.copyOf()
        newValues[index] = value
        val newGenerated = if (generated[index] == isGenerated) {
            generated
        } else {
            generated.copyOf().also { it[index] = isGenerated }
        }
        return StateSnapshot(newSeq, keys, newValues, newGenerated)
    }

    /**
     * A copy with a state that has had no value until now, numbered [newSeq].
     */
    fun withNewState(newSeq: Long, name: String, value: String, isGenerated: Boolean): StateSnapshot {
        val newValues = Array(values.size + 1) { i -> if (i < values.size) values[i] else value }
        val newGenerated =
            BooleanArray(generated.size + 1) { i -> if (i < generated.size) generated[i] else isGenerated }
        return StateSnapshot(newSeq, keys.plus(name), newValues, newGenerated)
    }

    private fun buildPacked(): String {
        val sb = StringBuilder()
        for (i in values.indices) {
            if (i > 0) {
                sb.append(';')
            }
            StateText.appendEscaped(sb, keys.names[i])
            sb.append(if (generated[i]) '~' else '=')
            StateText.appendEscaped(sb, values[i])
        }
        return sb.toString()
    }

    companion object {
        /**
         * Snapshot with no state values yet.
         */
        val EMPTY: StateSnapshot = StateSnapshot(0, StateKeySet.EMPTY, emptyArray(), BooleanArray(0))

        /**
         * Builds a snapshot from its parts, as a reader of a stored journal does.
         */
        fun of(seq: Long, names: List<String>, values: List<String>, generated: List<Boolean>): StateSnapshot {
            var keys = StateKeySet.EMPTY
            names.forEach { keys = keys.plus(it) }
            return StateSnapshot(seq, keys, values.toTypedArray(), generated.toBooleanArray())
        }
    }
}

/**
 * The names of the states a snapshot holds, with the attribute keys built from them, shared by every snapshot until a
 * new state has a value.
 */
private class StateKeySet(val names: Array<String>) {
    val valueKeys: Array<String> = Array(names.size) { AppStateKeys.VALUE + names[it] }
    val valueTypeKeys: Array<String> = Array(names.size) { AppStateKeys.VALUE_TYPE + names[it] }
    val endValueKeys: Array<String> = Array(names.size) { AppStateKeys.END_VALUE + names[it] }
    val endValueTypeKeys: Array<String> = Array(names.size) { AppStateKeys.END_VALUE_TYPE + names[it] }

    fun indexOf(name: String): Int {
        for (i in names.indices) {
            if (names[i] == name) {
                return i
            }
        }
        return -1
    }

    fun plus(name: String): StateKeySet = StateKeySet(Array(names.size + 1) { i -> if (i < names.size) names[i] else name })

    companion object {
        val EMPTY = StateKeySet(emptyArray())
    }
}
