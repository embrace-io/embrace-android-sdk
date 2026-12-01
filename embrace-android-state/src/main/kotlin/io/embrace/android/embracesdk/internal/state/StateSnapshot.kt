package io.embrace.android.embracesdk.internal.state

/**
 * A state the recorder has seen a value for, with the attribute keys derived from its name computed once.
 */
class StateSlot internal constructor(val name: String) {
    val valueKey: String = StateAttributes.VALUE_PREFIX + name
    val valueTypeKey: String = StateAttributes.VALUE_TYPE_PREFIX + name
    val endValueKey: String = StateAttributes.END_VALUE_PREFIX + name
    val endValueTypeKey: String = StateAttributes.END_VALUE_TYPE_PREFIX + name
    val staleKey: String = StateAttributes.STALE_PREFIX + name
}

/**
 * Every state's value at one point in the sequence. It is never modified after the recorder publishes it, so any thread may
 * read it without a lock. Successive snapshots share their [StateSlot]s; only the value array is copied.
 *
 * @param seq the number of the last change applied, or 0 before the first change
 * @param recordedAtMs when the recorder applied that change, by the SDK's clock
 */
class StateSnapshot internal constructor(
    val seq: Long,
    val recordedAtMs: Long,
    private val slots: Array<StateSlot>,
    private val values: Array<StateValue>,
) {
    val size: Int get() = slots.size

    val isEmpty: Boolean get() = slots.isEmpty()

    fun slot(index: Int): StateSlot = slots[index]

    fun value(index: Int): StateValue = values[index]

    fun valueOf(name: String): StateValue? {
        for (i in slots.indices) {
            if (slots[i].name == name) {
                return values[i]
            }
        }
        return null
    }

    internal fun indexOf(name: String): Int {
        for (i in slots.indices) {
            if (slots[i].name == name) {
                return i
            }
        }
        return -1
    }

    internal fun withValue(newSeq: Long, recordedAt: Long, index: Int, value: StateValue): StateSnapshot {
        val copy = values.copyOf()
        copy[index] = value
        return StateSnapshot(newSeq, recordedAt, slots, copy)
    }

    internal fun withNewState(newSeq: Long, recordedAt: Long, slot: StateSlot, value: StateValue): StateSnapshot {
        val newSlots = Array(slots.size + 1) { if (it < slots.size) slots[it] else slot }
        val newValues = Array(values.size + 1) { if (it < values.size) values[it] else value }
        return StateSnapshot(newSeq, recordedAt, newSlots, newValues)
    }

    @Volatile
    private var packedText: String? = null

    /**
     * The single-string form for Embrace's payload, built on first use and then reused for every log until the next change.
     */
    val packed: String
        get() = packedText ?: buildPacked().also { packedText = it }

    @Volatile
    private var plain: Array<String>? = null

    /**
     * The per-state attributes for a customer's exporter as alternating keys and values, built on first use.
     */
    fun plainAttributes(): Array<String> = plain ?: buildPlain().also { plain = it }

    private fun buildPacked(): String {
        val sb = StringBuilder()
        for (i in slots.indices) {
            StatePacked.append(sb, i, slots[i].name, values[i])
        }
        return sb.toString()
    }

    private fun buildPlain(): Array<String> {
        val out = ArrayList<String>(slots.size * 2 + 2)
        for (i in slots.indices) {
            out.add(slots[i].valueKey)
            out.add(values[i].text)
            if (values[i].generated) {
                out.add(slots[i].valueTypeKey)
                out.add(StateAttributes.SYSTEM)
            }
        }
        return out.toTypedArray()
    }

    companion object {
        val EMPTY: StateSnapshot = StateSnapshot(0, Long.MIN_VALUE, emptyArray(), emptyArray())
    }
}
