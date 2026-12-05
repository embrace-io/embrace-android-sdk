package io.embrace.android.embracesdk.internal.state.snapshot

import io.embrace.android.embracesdk.internal.state.StateAttributes

/**
 * Ordered state names for a snapshot plus their derived attribute keys. Instances are shared between snapshots and only replaced when
 * a new name appears, so keys are computed once per name rather than per change.
 */
class StateNames internal constructor(private val names: Array<String>) {

    val size: Int
        get() = names.size

    @Volatile
    private var valueKeys: Array<String>? = null

    @Volatile
    private var valueTypeKeys: Array<String>? = null

    operator fun get(index: Int): String = names[index]

    fun indexOf(name: String): Int = names.indexOf(name)

    /**
     * These names with [name] appended last.
     */
    fun plus(name: String): StateNames = StateNames(names + name)

    /**
     * The key the plain form gives the value of the state at [index]. Two readers that race to build the keys may each build them.
     */
    fun valueKey(index: Int): String {
        val keys = valueKeys ?: buildKeys(StateAttributes.VALUE_PREFIX).also { valueKeys = it }
        return keys[index]
    }

    /**
     * The key the plain form gives the value type of the state at [index].
     */
    fun valueTypeKey(index: Int): String {
        val keys = valueTypeKeys ?: buildKeys(StateAttributes.VALUE_TYPE_PREFIX).also { valueTypeKeys = it }
        return keys[index]
    }

    private fun buildKeys(prefix: String): Array<String> = Array(names.size) { prefix + names[it] }

    companion object {
        val NONE: StateNames = StateNames(emptyArray())
    }
}
