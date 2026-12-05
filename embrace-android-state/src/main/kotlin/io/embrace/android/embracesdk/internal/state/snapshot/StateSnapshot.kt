package io.embrace.android.embracesdk.internal.state.snapshot

import io.embrace.android.embracesdk.internal.state.model.StateKeys
import io.embrace.android.embracesdk.internal.state.model.StateValue

/**
 * The values of all states at a single moment, together with the latest change number at that moment. It never changes once made, so
 * one instance is internally consistent (all of it belongs to one point of the sequence) and safe to read unlocked.
 *
 * States are held in the order each was first given a value.
 *
 * @param recordedAtMs when the change that produced this snapshot was recorded, by the SDK's clock
 */
class StateSnapshot internal constructor(
    val sequence: Long,
    val recordedAtMs: Long,
    private val keys: Array<StateKeys>,
    private val values: Array<StateValue>,
) {

    // built by the first reader that needs it and then shared: readers that race may each build it, which is
    // cheaper than making them wait on each other
    @Volatile
    private var packedText: String? = null

    val size: Int get() = values.size

    fun isEmpty(): Boolean = values.isEmpty()

    fun keysAt(index: Int): StateKeys = keys[index]

    fun valueAt(index: Int): StateValue = values[index]

    fun valueOf(name: String): StateValue? {
        for (index in keys.indices) {
            if (keys[index].name == name) {
                return values[index]
            }
        }
        return null
    }

    /**
     * All values packed into a single string: `name=value` per state, joined by `;`, with `~` in place of `=` for a
     * generated value and a backslash escaping each of those characters within names and values.
     */
    fun packed(): String = packedText ?: pack().also { packedText = it }

    internal fun with(index: Int, stateKeys: StateKeys, value: StateValue, sequence: Long, recordedAtMs: Long): StateSnapshot {
        val isNewState = index == values.size
        val newKeys = if (isNewState) keys + stateKeys else keys
        val newValues = if (isNewState) values + value else values.copyOf().also { it[index] = value }
        return StateSnapshot(sequence, recordedAtMs, newKeys, newValues)
    }

    private fun pack(): String {
        val builder = StringBuilder(values.size * AVERAGE_PACKED_ENTRY_LENGTH)
        for (index in values.indices) {
            if (index > 0) {
                builder.append(ENTRY_SEPARATOR)
            }
            val value = values[index]
            builder.appendEscaped(keys[index].name)
            builder.append(if (value.generated) GENERATED_SEPARATOR else VALUE_SEPARATOR)
            builder.appendEscaped(value.text)
        }
        return builder.toString()
    }

    private fun StringBuilder.appendEscaped(text: String) {
        for (character in text) {
            when (character) {
                ENTRY_SEPARATOR, VALUE_SEPARATOR, GENERATED_SEPARATOR, ESCAPE -> append(ESCAPE)
                else -> Unit
            }
            append(character)
        }
    }

    companion object {
        private const val ENTRY_SEPARATOR = ';'
        private const val VALUE_SEPARATOR = '='
        private const val GENERATED_SEPARATOR = '~'
        private const val ESCAPE = '\\'
        private const val AVERAGE_PACKED_ENTRY_LENGTH = 32

        /**
         * The snapshot in force while no state has a value yet. It matches every moment before the first change.
         */
        val EMPTY: StateSnapshot = StateSnapshot(0, Long.MIN_VALUE, emptyArray(), emptyArray())
    }
}
