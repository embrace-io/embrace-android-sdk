package io.embrace.android.embracesdk.internal.state

/**
 * Immutable value of a single state at one sequence number, carrying precomputed attribute keys so
 * stamping logs and spans avoids string concatenation on hot paths.
 */
class StateEntry(
    val name: String,
    val value: String,
    val isSystem: Boolean,
    val valueKey: String = "${StateV2Constants.PREFIX_VALUE}$name",
    val valueTypeKey: String = "${StateV2Constants.PREFIX_VALUE_TYPE}$name",
    val endValueKey: String = "${StateV2Constants.PREFIX_END_VALUE}$name",
    val endValueTypeKey: String = "${StateV2Constants.PREFIX_END_VALUE_TYPE}$name",
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) {
            return true
        }
        if (other !is StateEntry) {
            return false
        }
        return name == other.name && value == other.value && isSystem == other.isSystem
    }

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + value.hashCode()
        result = 31 * result + isSystem.hashCode()
        return result
    }
}
