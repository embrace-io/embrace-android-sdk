package io.embrace.android.embracesdk.testcases.features.state.support

/**
 * A packed stamp as the SDK attaches it to a log, which lists each state's value.
 */
internal class PackedStateStamp(private val packed: String) {

    /**
     * The value each state has in the stamp, with whether it is marked as made up by the SDK.
     */
    fun parse(): Map<String, Pair<String, Boolean>> {
        val states = LinkedHashMap<String, Pair<String, Boolean>>()
        val name = StringBuilder()
        val value = StringBuilder()
        var inValue = false
        var generated = false
        var index = 0
        fun finish() {
            states[name.toString()] = value.toString() to generated
            name.setLength(0)
            value.setLength(0)
            inValue = false
            generated = false
        }
        while (index < packed.length) {
            val character = packed[index]
            when {
                character == '\\' -> {
                    index++
                    (if (inValue) value else name).append(packed[index])
                }

                character == ';' -> finish()
                !inValue && (character == '=' || character == '~') -> {
                    inValue = true
                    generated = character == '~'
                }

                else -> (if (inValue) value else name).append(character)
            }
            index++
        }
        if (name.isNotEmpty() || inValue) {
            finish()
        }
        return states
    }
}
