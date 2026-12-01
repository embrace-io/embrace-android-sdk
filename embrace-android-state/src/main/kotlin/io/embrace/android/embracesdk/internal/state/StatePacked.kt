package io.embrace.android.embracesdk.internal.state

/**
 * The single-string form of a set of state values for Embrace's payload: `name=value` pairs joined by `;`, with `~` in place of
 * `=` for a generated value, and a backslash before any `;`, `=`, `~` or `\` inside a name or value.
 */
object StatePacked {

    private const val ESCAPED = ";=~\\"

    fun pack(entries: List<Pair<String, StateValue>>): String {
        val sb = StringBuilder()
        entries.forEachIndexed { i, (name, value) -> append(sb, i, name, value) }
        return sb.toString()
    }

    internal fun append(sb: StringBuilder, index: Int, name: String, value: StateValue) {
        if (index > 0) {
            sb.append(';')
        }
        appendEscaped(sb, name)
        sb.append(if (value.generated) '~' else '=')
        appendEscaped(sb, value.text)
    }

    private fun appendEscaped(sb: StringBuilder, text: String) {
        for (c in text) {
            if (ESCAPED.indexOf(c) >= 0) {
                sb.append('\\')
            }
            sb.append(c)
        }
    }
}
