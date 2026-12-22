package io.embrace.android.embracesdk.internal.utils

import org.junit.Assert.assertEquals
import org.junit.Test

internal class PropertyUtilsTest {

    @Test
    fun `no truncation`() {
        val value = "a".repeat(100)
        assertEquals(value, PropertyUtils.truncate(value, 100))
    }

    @Test
    fun `basic truncation`() {
        val value = "a".repeat(110)
        assertEquals(value.take(97) + "...", PropertyUtils.truncate(value, 100))
    }

    @Test
    fun `max length shorter than the ellipsis does not throw`() {
        assertEquals("ab", PropertyUtils.truncate("abcdef", 2))
        assertEquals("", PropertyUtils.truncate("abcdef", 0))
        assertEquals("", PropertyUtils.truncate("abcdef", -1))
    }

    @Test
    fun `surrogate pairs are not split`() {
        assertEquals("", PropertyUtils.truncate("😀😀", 1))
        assertEquals("😀", PropertyUtils.truncate("😀😀", 3))
        assertEquals("a...", PropertyUtils.truncate("a😀bcdef", 5))
    }

    @Test
    fun `stack traces are capped at the length given`() {
        val atLimit = "a".repeat(32768)
        assertEquals(atLimit, PropertyUtils.truncateStacktrace(atLimit, 32768))
        assertEquals(32768, PropertyUtils.truncateStacktrace(atLimit + "a", 32768).length)
    }

    @Test
    fun `text stack traces keep whole lines unless that would lose more than half`() {
        assertEquals("line1\nline2", PropertyUtils.truncateStacktrace("line1\nline2\nline3", 14))
        assertEquals("ab\ncdefghij", PropertyUtils.truncateStacktrace("ab\ncdefghijklmnop", 11))
        assertEquals("abcdefghij", PropertyUtils.truncateStacktrace("abcdefghijklmnop", 10))
    }

    @Test
    fun `JSON stack traces keep whole frames and stay valid JSON`() {
        val json = "[\"frame1\",\"frame2\",\"frame3\"]"
        assertEquals("[\"frame1\",\"frame2\"]", PropertyUtils.truncateStacktrace(json, 25))
        assertEquals("[\"frame1\"]", PropertyUtils.truncateStacktrace(json, 18))
        assertEquals("[\"a\\\"b\",\"c\"]", PropertyUtils.truncateStacktrace("[\"a\\\"b\",\"c\",\"d\"]", 15))
    }

    @Test
    fun `a stack trace whose first frame or line is too long is cut rather than emptied`() {
        assertEquals("[\"fram\"]", PropertyUtils.truncateStacktrace("[\"frame1\",\"frame2\"]", 8))
        assertEquals("[\"\\u00e9\"]", PropertyUtils.truncateStacktrace("[\"\\u00e9\\u00e9\"]", 11))
        assertEquals("abcde", PropertyUtils.truncateStacktrace("abcdefgh\nij", 5))
        assertEquals("\n", PropertyUtils.truncateStacktrace("\nabc", 1))
        assertEquals("[\"abcd\"]", PropertyUtils.truncateStacktrace("[ \"abcdefgh\"]", 8))
        // a short escape before the closing quote ends the cut there; a lone surrogate is one character, as it came
        assertEquals("[\"a\"]", PropertyUtils.truncateStacktrace("[      \"a\\u1\"]", 13))
        assertEquals("[\"a\"]", PropertyUtils.truncateStacktrace("[    \"a\\u12\"]", 12))
        assertEquals("[\"a\uD83D\"]", PropertyUtils.truncateStacktrace("[  \"a\uD83D\"]", 7))
        assertEquals("[\"\uD83D\"]", PropertyUtils.truncateStacktrace("[\"\uD83D\\\"abcdef\"]", 6))
        assertEquals("[\"\uD83D\"]", PropertyUtils.truncateStacktrace("[\"\uD83D\\u0041xxxx\"]", 8))
        assertEquals("", PropertyUtils.truncateStacktrace("\uD83D\uDE00a", 1))
    }
}
