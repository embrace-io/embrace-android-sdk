package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.PropertyUtils

/**
 * Pure validation, truncation, and encoding utilities shared across state capture components.
 */
object StateValidation {

    fun isValidStateName(name: String): Boolean {
        if (name.isEmpty() || name.length > StateV2Constants.MAX_STATE_NAME_LENGTH) {
            return false
        }
        for (i in name.indices) {
            val ch = name[i]
            val valid = (ch in 'a'..'z') || (ch in '0'..'9') || ch == '-'
            if (!valid) {
                return false
            }
        }
        return true
    }

    fun isReservedDeclarationKey(key: String): Boolean =
        key == StateV2Constants.STATE_ATTR_STEM_NO_DOT ||
            key.startsWith(StateV2Constants.STATE_ATTR_STEM) ||
            key == StateV2Constants.LEGACY_STATE_ATTR_STEM_NO_DOT ||
            key.startsWith(StateV2Constants.LEGACY_STATE_ATTR_STEM)

    fun isReservedAppStateAttributeKey(key: String): Boolean =
        key.startsWith(StateV2Constants.STATE_ATTR_STEM)

    fun truncateStateValue(value: String): String =
        PropertyUtils.truncate(value, StateV2Constants.MAX_VALUE_LENGTH)

    fun truncateAttributeKey(key: String): String =
        PropertyUtils.truncate(key, StateV2Constants.MAX_ATTRIBUTE_KEY_LENGTH)

    /**
     * Filters and truncates declared attribute keys: drops reserved stems and blank keys (judged
     * before truncation), deduplicates on the truncated key, and keeps at most 7 in declaration order.
     */
    fun normalizeDeclaredKeys(rawKeys: List<String>): Set<String> {
        if (rawKeys.isEmpty()) {
            return emptySet()
        }
        val result = LinkedHashSet<String>(minOf(rawKeys.size, StateV2Constants.MAX_DECLARED_ATTRIBUTE_KEYS))
        for (rawKey in rawKeys) {
            val cutKey = normalizeSingleDeclaredKey(rawKey)
            if (cutKey != null) {
                result.add(cutKey)
                if (result.size >= StateV2Constants.MAX_DECLARED_ATTRIBUTE_KEYS) {
                    break
                }
            }
        }
        return result
    }

    private fun normalizeSingleDeclaredKey(rawKey: String): String? {
        if (rawKey.isBlank() || isReservedDeclarationKey(rawKey)) {
            return null
        }
        val cutKey = truncateAttributeKey(rawKey)
        return cutKey.takeUnless(::isReservedDeclarationKey)
    }

    /**
     * Keeps only attributes whose truncated key is in [declaredKeys]. Blank keys are dropped before
     * truncation; when two supplied keys truncate to the same key, the first wins.
     */
    fun filterChangeAttributes(
        rawAttributes: Map<String, String>,
        declaredKeys: Set<String>,
    ): Map<String, String> {
        if (rawAttributes.isEmpty() || declaredKeys.isEmpty()) {
            return emptyMap()
        }
        var result: LinkedHashMap<String, String>? = null
        for ((rawKey, rawValue) in rawAttributes) {
            val cutKey = if (rawKey.isBlank()) null else truncateAttributeKey(rawKey).takeIf { it in declaredKeys }
            if (cutKey != null) {
                val target = result ?: LinkedHashMap<String, String>(declaredKeys.size).also { result = it }
                if (!target.containsKey(cutKey)) {
                    target[cutKey] = truncateStateValue(rawValue)
                }
            }
        }
        return result ?: emptyMap()
    }

    fun buildPackedString(entries: List<StateEntry>): String {
        val sb = StringBuilder(entries.size * 24)
        for (i in entries.indices) {
            if (i > 0) {
                sb.append(';')
            }
            val entry = entries[i]
            appendEscaped(sb, entry.name)
            sb.append(if (entry.isSystem) '~' else '=')
            appendEscaped(sb, entry.value)
        }
        return sb.toString()
    }

    fun buildPackedString(entries: Array<StateEntry>): String {
        val sb = StringBuilder(entries.size * 24)
        for (i in entries.indices) {
            if (i > 0) {
                sb.append(';')
            }
            val entry = entries[i]
            appendEscaped(sb, entry.name)
            sb.append(if (entry.isSystem) '~' else '=')
            appendEscaped(sb, entry.value)
        }
        return sb.toString()
    }

    fun saturatingAdd(a: Int, b: Int): Int {
        if (b <= 0) {
            return a
        }
        val sum = a.toLong() + b.toLong()
        return if (sum >= Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
    }

    private fun appendEscaped(sb: StringBuilder, text: String) {
        for (i in text.indices) {
            val ch = text[i]
            if (needsPackingEscape(ch)) {
                sb.append('\\')
            }
            sb.append(ch)
        }
    }

    private fun needsPackingEscape(ch: Char): Boolean = when (ch) {
        ';', '=', '~', '\\' -> true
        else -> false
    }
}
