package io.embrace.android.embracesdk.internal.config.source

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class EtagValidationTest {

    @Test
    fun `256 characters is the longest valid etag`() {
        assertTrue(isValidEtag("a".repeat(256)))
        assertFalse(isValidEtag("a".repeat(257)))
    }

    @Test
    fun `weak and quoted etags are valid`() {
        assertTrue(isValidEtag("W/\"x\""))
        assertTrue(isValidEtag("\"abc-123\""))
        assertTrue(isValidEtag("W/\"a b\""))
    }

    @Test
    fun `a tab, a control character, DEL, non-ASCII and blank are invalid`() {
        assertFalse(isValidEtag("a\tb"))
        assertFalse(isValidEtag("a\nb"))
        assertFalse(isValidEtag("a\u007Fb"))
        assertFalse(isValidEtag("café"))
        assertFalse(isValidEtag(""))
        assertFalse(isValidEtag("   "))
    }
}
