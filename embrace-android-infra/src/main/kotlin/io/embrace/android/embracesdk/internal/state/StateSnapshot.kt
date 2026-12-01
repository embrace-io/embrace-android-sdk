package io.embrace.android.embracesdk.internal.state

/**
 * Immutable set of state values tagged with the [sequence] of the change that produced it.
 */
class StateSnapshot internal constructor(
    /**
     * The number of the change that produced this snapshot. 0 before any change.
     */
    val sequence: Long,

    /**
     * When the recorder made this snapshot, by the SDK's clock.
     */
    val recordedAtMs: Long,
    private val names: Array<String>,
    private val valueKeys: Array<String>,
    private val values: Array<StateValue>,
) {

    @Volatile
    private var packedText: String? = null

    /**
     * How many states have a value.
     */
    val size: Int
        get() = names.size

    fun nameAt(index: Int): String = names[index]

    fun valueAt(index: Int): StateValue = values[index]

    /**
     * The attribute key the state at [index] has when each state is written under a key of its own.
     */
    fun valueKeyAt(index: Int): String = valueKeys[index]

    /**
     * The value of the state called [name], or null if it has none.
     */
    fun valueOf(name: String): StateValue? {
        for (index in names.indices) {
            if (names[index] == name) {
                return values[index]
            }
        }
        return null
    }

    /**
     * All values as one string. It is assembled the first time it is asked for and then kept, so every reader of this snapshot
     * shares one instance.
     */
    fun packed(): String = packedText ?: packStates(names, values).also { packedText = it }

    /**
     * A copy with [value] as the value of the state at [index].
     */
    internal fun withValueAt(index: Int, value: StateValue, sequence: Long, recordedAtMs: Long): StateSnapshot {
        val copy = values.copyOf()
        copy[index] = value
        return StateSnapshot(sequence, recordedAtMs, names, valueKeys, copy)
    }

    /**
     * A copy with [value] appended as the value of the state called [name].
     */
    internal fun withAppendedValue(name: String, value: StateValue, sequence: Long, recordedAtMs: Long): StateSnapshot =
        StateSnapshot(
            sequence = sequence,
            recordedAtMs = recordedAtMs,
            names = names + name,
            valueKeys = valueKeys + (StateKeys.VALUE_PREFIX + name),
            values = values + value,
        )

    companion object {

        /**
         * The snapshot before any state has a value.
         */
        @JvmField
        val EMPTY: StateSnapshot = StateSnapshot(0, Long.MIN_VALUE, emptyArray(), emptyArray(), emptyArray())

        /**
         * Builds a snapshot from parallel arrays, for values that were read back rather than recorded.
         */
        fun of(sequence: Long, names: List<String>, values: List<StateValue>): StateSnapshot = StateSnapshot(
            sequence = sequence,
            recordedAtMs = Long.MIN_VALUE,
            names = names.toTypedArray(),
            valueKeys = Array(names.size) { StateKeys.VALUE_PREFIX + names[it] },
            values = values.toTypedArray(),
        )
    }
}

private const val SEPARATOR = ';'
private const val ASSIGNMENT = '='
private const val GENERATED_MARKER = '~'
private const val ESCAPE = '\\'

private fun packStates(names: Array<String>, values: Array<StateValue>): String {
    val builder = StringBuilder(names.size * 24)
    for (index in names.indices) {
        if (index > 0) {
            builder.append(SEPARATOR)
        }
        builder.appendEscaped(names[index])
        builder.append(if (values[index].generated) GENERATED_MARKER else ASSIGNMENT)
        builder.appendEscaped(values[index].text)
    }
    return builder.toString()
}

private fun StringBuilder.appendEscaped(text: String) {
    for (character in text) {
        when (character) {
            SEPARATOR, ASSIGNMENT, GENERATED_MARKER, ESCAPE -> append(ESCAPE)
        }
        append(character)
    }
}
