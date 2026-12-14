package io.embrace.android.embracesdk.internal.utils

import io.embrace.android.embracesdk.internal.utils.NetworkUtils.stripUrl
import io.embrace.android.embracesdk.internal.utils.NetworkUtils.stripUrlsInText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import kotlin.random.Random

/**
 * Red-team cases for URL stripping that NetworkUtilsTest does not cover. Belongs beside it, in
 * embrace-android-config/src/test/kotlin/io/embrace/android/embracesdk/internal/utils/.
 *
 * Run: ./gradlew :embrace-android-config:test --tests "*NetworkUtilsRedTeamTest"
 */
internal class NetworkUtilsRedTeamTest {

    @Test
    fun `A6 - an at sign in the path or the query does not strip the host`() {
        assertEquals("https://example.com/users/@me", stripUrl("https://example.com/users/@me?x=1"))
        assertEquals("https://example.com", stripUrl("https://example.com?email=a@b.com"))
        assertEquals("https://example.com/a", stripUrl("https://example.com/a#frag?x=1"))
    }

    /**
     * Finding: the query cut runs before the userinfo is looked for, so a password holding an unencoded '?' or '#'
     * leaves the user name and the start of the password in url.full.
     */
    @Test
    fun `finding - a question mark or hash inside the userinfo leaves no credential behind`() {
        assertFalse(stripUrl("https://user:pa?ss@example.com/path").contains("user"))
        assertFalse(stripUrl("https://user:pa#ss@example.com/path").contains("user"))
    }

    @Test
    fun `A6 - text without a scheme separator is returned unchanged`() {
        assertEquals("mailto:a@b.com?subject=x", stripUrlsInText("mailto:a@b.com?subject=x"))
        assertEquals("data:text/plain;base64,AAAA?x=1", stripUrlsInText("data:text/plain;base64,AAAA?x=1"))
    }

    @Test
    fun `A6 - every URL in a message loses its userinfo, query and fragment`() {
        assertEquals(
            "failed https://a.com/x then https://b.com/y",
            stripUrlsInText("failed https://a.com/x?token=1, then https://u:p@b.com/y#z."),
        )
        assertFalse(stripUrlsInText("tried https://a.com/x?token=1,https://b.com/y?token=2").contains("token"))
        assertFalse(stripUrlsInText("(https://a.com/x?token=1) and [https://b.com/y?token=2]").contains("token"))
    }

    @Test
    fun `A6 - the scan matches the regex it replaced on random input`() {
        val regex = Regex("[A-Za-z][A-Za-z0-9+.-]*://[^\\s\"'<>]+")
        val alphabet = "ab1+.-:/?#@ \t\n\"'<>_Z9".toCharArray()
        val random = Random(42)
        repeat(200_000) {
            val input = buildString { repeat(random.nextInt(0, 14)) { append(alphabet[random.nextInt(alphabet.size)]) } }
            assertEquals(input, regex.replace(input) { match -> stripUrl(match.value) }, stripUrlsInText(input))
        }
    }

    @Test
    fun `A6 - a message with thousands of URLs is stripped`() {
        val text = buildString { repeat(20_000) { append("GET https://u:p@h.example/p?q=$it failed; ") } }
        val stripped = stripUrlsInText(text)
        assertFalse(stripped.contains("u:p@"))
        assertFalse(stripped.contains("?q="))
    }
}
