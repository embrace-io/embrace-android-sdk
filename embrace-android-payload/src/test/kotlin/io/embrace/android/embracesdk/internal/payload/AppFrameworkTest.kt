package io.embrace.android.embracesdk.internal.payload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class AppFrameworkTest {

    @Test
    fun `from int`() {
        assertEquals(AppFramework.Native, AppFramework.fromInt(1))
        assertEquals(AppFramework.ReactNative, AppFramework.fromInt(2))
        assertEquals(AppFramework.Unity, AppFramework.fromInt(3))
        assertEquals(AppFramework.Flutter, AppFramework.fromInt(4))
    }

    @Test
    fun `from string`() {
        assertNull(AppFramework.fromString(null))
        assertEquals(AppFramework.Native, AppFramework.fromString("native"))
        assertEquals(AppFramework.ReactNative, AppFramework.fromString("react_native"))
        assertEquals(AppFramework.Unity, AppFramework.fromString("unity"))
        assertEquals(AppFramework.Flutter, AppFramework.fromString("flutter"))
    }
}
