package io.embrace.android.embracesdk.internal.state.snapshot

import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateValue

/**
 * Immutable set of state values as of sequence number [seq]. Each change produces a new instance, so readers on any thread see a
 * consistent set without locking.
 *
 * The packed text is built lazily on first use and cached on the instance; concurrent first readers may each build it, which is
 * harmless since the result is identical.
 */
class StateSnapshot private constructor(
    val seq: Long,
    private val names: StateNames,
    private val values: Array<StateValue>,
) {

    @Volatile
    private var packed: String? = null

    val size: Int
        get() = values.size

    val isEmpty: Boolean
        get() = values.isEmpty()

    fun nameAt(index: Int): String = names[index]

    fun valueAt(index: Int): StateValue = values[index]

    fun valueOf(name: String): StateValue? = names.indexOf(name).takeIf { it >= 0 }?.let(values::get)

    /**
     * Single-string encoding: `name=value` entries joined by `;`, using `~` instead of `=` for generated values, with `;`, `=`, `~` and
     * `\` escaped by a leading `\`.
     */
    fun packed(): String = packed ?: buildPacked().also { packed = it }

    /**
     * Emits the unpacked attributes to [action] in state order, preceding each SDK-generated value with its value type key.
     */
    inline fun forEachPlainAttribute(action: (key: String, value: String) -> Unit) {
        for (index in 0 until size) {
            val value = valueAt(index)
            if (value.generated) {
                action(valueTypeKeyAt(index), StateAttributes.VALUE_TYPE_SYSTEM)
            }
            action(valueKeyAt(index), value.text)
        }
    }

    fun valueKeyAt(index: Int): String = names.valueKey(index)

    fun valueTypeKeyAt(index: Int): String = names.valueTypeKey(index)

    /**
     * A copy numbered [seq] in which the state [name] has [value], added last if it had none.
     */
    fun withValue(seq: Long, name: String, value: StateValue): StateSnapshot {
        val index = names.indexOf(name)
        return if (index >= 0) {
            StateSnapshot(seq, names, values.copyOf().apply { set(index, value) })
        } else {
            StateSnapshot(seq, names.plus(name), values + value)
        }
    }

    private fun buildPacked(): String {
        val builder = StringBuilder()
        for (index in values.indices) {
            if (index > 0) {
                builder.append(';')
            }
            builder.appendEscaped(names[index])
            builder.append(if (values[index].generated) '~' else '=')
            builder.appendEscaped(values[index].text)
        }
        return builder.toString()
    }

    companion object {

        /** Snapshot with no values, used until the first update. */
        val EMPTY: StateSnapshot = StateSnapshot(0, StateNames.NONE, emptyArray())
    }
}

private fun StringBuilder.appendEscaped(text: String) {
    for (char in text) {
        if (char in ESCAPED_CHARACTERS) {
            append('\\')
        }
        append(char)
    }
}

private const val ESCAPED_CHARACTERS = ";=~\\"
