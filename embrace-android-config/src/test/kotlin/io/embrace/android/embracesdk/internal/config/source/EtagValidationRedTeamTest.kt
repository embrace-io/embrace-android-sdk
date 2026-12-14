package io.embrace.android.embracesdk.internal.config.source

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Red-team cases for [isValidEtag] that no SDK test covers. Belongs beside OkHttpRemoteConfigSourceTest.
 *
 * Run: ./gradlew :embrace-android-config:test --tests "*EtagValidationRedTeamTest"
 */
internal class EtagValidationRedTeamTest {

    @Test
    fun `C14 case 14 - 256 characters is the longest valid ETag`() {
        assertTrue(isValidEtag("a".repeat(256)))
        assertFalse(isValidEtag("a".repeat(257)))
    }

    @Test
    fun `C14 case 15 - weak and quoted ETags are valid`() {
        assertTrue(isValidEtag("W/\"x\""))
        assertTrue(isValidEtag("\"abc-123\""))
    }

    @Test
    fun `C14 case 15 - a tab, a control character, DEL and non-ASCII are invalid`() {
        assertFalse(isValidEtag("a\tb"))
        assertFalse(isValidEtag("a\nb"))
        assertFalse(isValidEtag("a\u007Fb"))
        assertFalse(isValidEtag("café"))
    }

    @Test
    fun `C14 case 15 - an empty ETag is valid, which the contract does not say`() {
        assertTrue(isValidEtag(""))
    }
}
