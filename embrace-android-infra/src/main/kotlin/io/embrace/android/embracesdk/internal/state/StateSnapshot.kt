package io.embrace.android.embracesdk.internal.state

import java.util.concurrent.atomic.AtomicReferenceArray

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
        for (i in names.indices) {
            if (names[i] == name) {
                return values[i]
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
     * A copy with [value] as the value of the state at [index], or appended for [name] when [index] is negative.
     */
    internal fun with(index: Int, name: String, value: StateValue, sequence: Long, recordedAtMs: Long): StateSnapshot {
        if (index >= 0) {
            val copy = values.copyOf()
            copy[index] = value
            return StateSnapshot(sequence, recordedAtMs, names, valueKeys, copy)
        }
        return StateSnapshot(
            sequence = sequence,
            recordedAtMs = recordedAtMs,
            names = names + name,
            valueKeys = valueKeys + (StateKeys.VALUE_PREFIX + name),
            values = values + value,
        )
    }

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
private const val ASSIGN = '='
private const val GENERATED = '~'
private const val ESCAPE = '\\'

private fun packStates(names: Array<String>, values: Array<StateValue>): String {
    val out = StringBuilder(names.size * 24)
    for (i in names.indices) {
        if (i > 0) {
            out.append(SEPARATOR)
        }
        out.appendEscaped(names[i])
        out.append(if (values[i].generated) GENERATED else ASSIGN)
        out.appendEscaped(values[i].text)
    }
    return out.toString()
}

private fun StringBuilder.appendEscaped(text: String) {
    for (ch in text) {
        when (ch) {
            SEPARATOR, ASSIGN, GENERATED, ESCAPE -> append(ESCAPE)
        }
        append(ch)
    }
}

/**
 * The most recent snapshots, so that a time in the recent past can be matched to the values that held then. One thread adds at
 * a time, and any thread reads with no lock.
 */
internal class SnapshotWindow(private val capacity: Int) {

    private val ring = AtomicReferenceArray<StateSnapshot?>(capacity)

    @Volatile
    private var newest = 0L

    init {
        ring.set(0, StateSnapshot.EMPTY)
    }

    /**
     * Adds [snapshot], whose number must be one above the last added.
     */
    fun add(snapshot: StateSnapshot) {
        ring.set(slot(snapshot.sequence), snapshot)
        newest = snapshot.sequence
    }

    /**
     * The newest snapshot made at or before [timeMs], or null when every snapshot still held is newer than that.
     */
    fun find(timeMs: Long): StateSnapshot? {
        var sequence = newest
        val oldest = (sequence - capacity + 1).coerceAtLeast(0)
        while (sequence >= oldest) {
            val snapshot = ring.get(slot(sequence))

            // a slot holding another number was reused while this read was under way, so what it held has left the window
            if (snapshot == null || snapshot.sequence != sequence) {
                return null
            }
            if (snapshot.recordedAtMs <= timeMs) {
                return snapshot
            }
            sequence--
        }
        return null
    }

    private fun slot(sequence: Long): Int = (sequence % capacity).toInt()
}
