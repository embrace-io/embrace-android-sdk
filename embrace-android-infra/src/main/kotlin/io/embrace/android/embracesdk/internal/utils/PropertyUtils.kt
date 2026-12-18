package io.embrace.android.embracesdk.internal.utils

object PropertyUtils {

    private const val END_CHARS = "..."

    /**
     * Cuts a stack trace to at most [maxLength] characters without making it unreadable. A JSON array of frames keeps
     * whole frames and stays valid JSON; text keeps whole lines. The result is empty only where [maxLength] cannot hold
     * the first character, as for a surrogate pair at a length of 1.
     */
    fun truncateStacktrace(value: String, maxLength: Int): String {
        if (value.length <= maxLength) {
            return value
        }
        return if (value.startsWith('[') && value.endsWith(']')) {
            truncateJsonStacktrace(value, maxLength) ?: truncateTextStacktrace(value, maxLength)
        } else {
            truncateTextStacktrace(value, maxLength)
        }
    }

    private fun truncateTextStacktrace(value: String, maxLength: Int): String {
        val end = value.lastIndexOf('\n', maxLength)
        // a line break early in the value would throw most of the allowance away, so cut mid-line instead
        return if (end > 0 && end >= maxLength / 2) value.substring(0, end) else value.takeWithoutSplitting(maxLength)
    }

    /**
     * Keeps the longest run of whole string elements that fits with the closing bracket, or the first element cut to
     * fit. Returns null when [value] is not an array of strings, so the caller can fall back to a text cut.
     */
    private fun truncateJsonStacktrace(value: String, maxLength: Int): String? {
        var lastFit = -1
        var firstQuote = -1
        var firstEnd = -1
        var index = 1
        while (index < value.length - 1) {
            when (value[index]) {
                '"' -> {
                    val end = value.endOfJsonString(index) ?: return null
                    if (firstQuote < 0) {
                        firstQuote = index
                        firstEnd = end
                    }
                    if (end + 2 > maxLength) {
                        break
                    }
                    lastFit = end
                    index = end + 1
                }
                ',', ' ' -> index++
                else -> return null
            }
        }
        if (lastFit >= 0) {
            return value.substring(0, lastFit + 1) + "]"
        }
        return if (firstQuote < 0) null else value.cutFirstJsonString(firstQuote, firstEnd, maxLength)
    }

    /**
     * The index of the quote that closes the JSON string opening at [start], or null when it never closes.
     */
    private fun String.endOfJsonString(start: Int): Int? {
        var index = start + 1
        while (index < length) {
            when (this[index]) {
                '\\' -> index += 2
                '"' -> return index
                else -> index++
            }
        }
        return null
    }

    /**
     * The JSON string opening at [quote] and closing at [closingQuote] cut to fit, as the only element of an array with
     * no whitespace around it. An escape or a surrogate pair is kept whole or not at all.
     */
    private fun String.cutFirstJsonString(quote: Int, closingQuote: Int, maxLength: Int): String? {
        // room for the opening bracket and quote, and the closing quote and bracket
        val contentLength = maxLength - 4
        if (contentLength <= 0) {
            return null
        }
        val start = quote + 1
        var end = start
        while (end < closingQuote && end - start < contentLength) {
            val step = when {
                this[end] == '\\' -> if (this[end + 1] == 'u') 6 else 2
                Character.isHighSurrogate(this[end]) && Character.isLowSurrogate(this[end + 1]) -> 2
                else -> 1
            }
            // a short escape before the closing quote would otherwise step past it
            if (end + step > closingQuote || end - start + step > contentLength) {
                break
            }
            end += step
        }
        return "[\"" + substring(start, end) + "\"]"
    }

    fun truncate(value: String, maxLength: Int): String {
        if (value.length <= maxLength) {
            return value
        }
        if (maxLength <= END_CHARS.length) {
            return value.takeWithoutSplitting(maxLength)
        }
        return "${value.takeWithoutSplitting(maxLength - END_CHARS.length)}$END_CHARS"
    }

    private fun String.takeWithoutSplitting(n: Int): String {
        val end = n.coerceAtLeast(0)
        return if (end > 0 && Character.isHighSurrogate(this[end - 1])) take(end - 1) else take(end)
    }
}
