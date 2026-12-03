package io.embrace.android.embracesdk.internal.state

/**
 * An immutable view of all state values together with the sequence of the latest change. Instances are never mutated
 * after publication, so they are safe to share across threads without synchronization.
 *
 * States are held in the order they first got a value. [recordedAtMs] is when the recorder made the snapshot, which
 * is what a time is placed by.
 */
class StateSnapshot private constructor(
    val sequence: Long,
    val recordedAtMs: Long,
    private val declarations: Array<StateDeclaration>,
    private val values: Array<String>,
    private val generated: BooleanArray,
) {
    // Lazily computed and cached. Concurrent first readers may compute it twice; the result is identical.
    @Volatile
    private var packedText: String? = null

    /** How many states have a value. */
    val size: Int get() = values.size

    fun declarationAt(index: Int): StateDeclaration = declarations[index]

    fun nameAt(index: Int): String = declarations[index].name

    fun valueAt(index: Int): String = values[index]

    fun isGeneratedAt(index: Int): Boolean = generated[index]

    /** The position of the state named [name], or -1 if it has no value in this snapshot. */
    fun indexOf(name: String): Int {
        for (index in declarations.indices) {
            if (declarations[index].name == name) {
                return index
            }
        }
        return -1
    }

    /**
     * All values serialized as `name=value` pairs separated by `;`, using `~` instead of `=` to flag a
     * generated value, with `\` escaping those characters wherever they occur in a name or value.
     */
    fun packed(): String = packedText ?: buildPacked().also { packedText = it }

    /** A copy in which the state at [index] has a new value. */
    internal fun withValue(
        index: Int,
        sequence: Long,
        recordedAtMs: Long,
        value: String,
        generated: Boolean,
    ): StateSnapshot {
        val newValues = values.copyOf()
        val newGenerated = this.generated.copyOf()
        newValues[index] = value
        newGenerated[index] = generated
        return StateSnapshot(sequence, recordedAtMs, declarations, newValues, newGenerated)
    }

    /** A copy with one more state, which takes the last position. */
    internal fun withState(
        declaration: StateDeclaration,
        sequence: Long,
        recordedAtMs: Long,
        value: String,
        generated: Boolean,
    ): StateSnapshot = StateSnapshot(
        sequence = sequence,
        recordedAtMs = recordedAtMs,
        declarations = declarations + declaration,
        values = values + value,
        generated = this.generated + generated,
    )

    private fun buildPacked(): String {
        val builder = StringBuilder()
        for (index in values.indices) {
            if (index > 0) {
                builder.append(SEPARATOR)
            }
            builder.appendEscaped(declarations[index].name)
            builder.append(if (generated[index]) GENERATED_MARK else VALUE_MARK)
            builder.appendEscaped(values[index])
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
        private const val VALUE_MARK = '='
        private const val GENERATED_MARK = '~'
        private const val ESCAPE = '\\'
        private const val ESCAPED = ";=~\\"

        /** The initial, empty snapshot, valid for any timestamp. */
        val EMPTY: StateSnapshot = StateSnapshot(0L, Long.MIN_VALUE, emptyArray(), emptyArray(), BooleanArray(0))

        /**
         * Builds a snapshot from values read back from a session part's journal, which holds the states by name only.
         */
        fun of(sequence: Long, names: List<String>, values: List<String>, generated: List<Boolean>): StateSnapshot =
            StateSnapshot(
                sequence = sequence,
                recordedAtMs = Long.MIN_VALUE,
                declarations = Array(names.size) { StateDeclaration(names[it], 0, emptyList(), null) },
                values = values.toTypedArray(),
                generated = generated.toBooleanArray(),
            )
    }
}
