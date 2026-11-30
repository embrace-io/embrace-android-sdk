package io.embrace.android.embracesdk.internal.state

/**
 * The attribute keys written for one state, built once so that stamping telemetry never concatenates strings.
 */
class StateKeys(val name: String) {
    val value: String = StateAttributes.VALUE_PREFIX + name
    val valueType: String = StateAttributes.VALUE_TYPE_PREFIX + name
    val endValue: String = StateAttributes.END_VALUE_PREFIX + name
    val endValueType: String = StateAttributes.END_VALUE_TYPE_PREFIX + name
    val stale: String = StateAttributes.STALE_PREFIX + name
}

/**
 * An immutable view of all state values as of one sequence number. Because instances never change, readers on any thread
 * get a consistent picture without locking.
 *
 * States are held in the order in which each first got a value.
 */
class StateSnapshot internal constructor(
    /**
     * Sequence number of the newest change reflected here. Zero for the empty snapshot.
     */
    val sequence: Long,

    /**
     * When this snapshot replaced the one before it, on the SDK clock.
     */
    val recordedAtMs: Long,
    private val keys: Array<StateKeys>,
    private val values: Array<StateValue>,
) {
    val size: Int get() = keys.size

    fun isEmpty(): Boolean = keys.isEmpty()

    fun keysAt(index: Int): StateKeys = keys[index]

    fun nameAt(index: Int): String = keys[index].name

    fun valueAt(index: Int): StateValue = values[index]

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
        return if (index < 0) null else values[index]
    }

    /**
     * The sequence number as text, built on first use and then shared by everything stamped from this snapshot.
     */
    val sequenceText: String by lazy(LazyThreadSafetyMode.PUBLICATION) { sequence.toString() }

    /**
     * Every state's value in one string, built on first use and then shared by everything stamped from this snapshot.
     */
    val packed: String by lazy(LazyThreadSafetyMode.PUBLICATION) { packStateValues(size, ::nameAt, ::valueAt) }

    /**
     * A copy of this snapshot in which the state [stateKeys] names has [value], numbered [sequence].
     */
    fun with(stateKeys: StateKeys, index: Int, value: StateValue, sequence: Long, recordedAtMs: Long): StateSnapshot {
        val newKeys: Array<StateKeys>
        val newValues: Array<StateValue>
        if (index >= 0) {
            newKeys = keys
            newValues = values.copyOf()
            newValues[index] = value
        } else {
            newKeys = keys + stateKeys
            newValues = values + value
        }
        return StateSnapshot(sequence, recordedAtMs, newKeys, newValues)
    }

    companion object {
        /**
         * The empty starting point. Its recording time sorts ahead of every real timestamp.
         */
        val EMPTY: StateSnapshot = StateSnapshot(0L, Long.MIN_VALUE, emptyArray(), emptyArray())
    }
}

/**
 * Supplies snapshots to whatever stamps telemetry. Neither call takes a lock.
 */
interface StateSnapshotSource {

    /**
     * The snapshot that holds now.
     */
    fun current(): StateSnapshot

    /**
     * The snapshot that held at [timeMs] on the SDK clock, or null if that is further back than the snapshots still kept.
     */
    fun at(timeMs: Long): StateSnapshot?

    /**
     * The snapshot numbered [sequence], or null if it is no longer kept.
     */
    fun numbered(sequence: Long): StateSnapshot?
}

/**
 * Packs [count] named values into one string: `name=value` pairs joined by `;`, with `~` in place of `=` for a generated value.
 * A backslash precedes each literal occurrence of those three characters, and of the backslash itself.
 */
fun packStateValues(count: Int, nameAt: (Int) -> String, valueAt: (Int) -> StateValue): String {
    val builder = StringBuilder()
    for (i in 0 until count) {
        if (i > 0) {
            builder.append(';')
        }
        val value = valueAt(i)
        builder.appendEscaped(nameAt(i))
        builder.append(if (value.generated) '~' else '=')
        builder.appendEscaped(value.text)
    }
    return builder.toString()
}

private const val PACKED_SPECIAL_CHARS = ";=~\\"

private fun StringBuilder.appendEscaped(text: String) {
    for (c in text) {
        if (c in PACKED_SPECIAL_CHARS) {
            append('\\')
        }
        append(c)
    }
}
