package io.embrace.android.embracesdk.internal.serialization

import io.embrace.android.embracesdk.internal.payload.AppFramework
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class AppFrameworkSerializerTest {

    @Test
    fun `encodes app framework as its integer value`() {
        assertEquals("1", embraceJson.encodeToString(AppFrameworkSerializer, AppFramework.Native))
        assertEquals("2", embraceJson.encodeToString(AppFrameworkSerializer, AppFramework.ReactNative))
        assertEquals("3", embraceJson.encodeToString(AppFrameworkSerializer, AppFramework.Unity))
        assertEquals("4", embraceJson.encodeToString(AppFrameworkSerializer, AppFramework.Flutter))
    }

    @Test
    fun `decodes known integer values`() {
        assertEquals(AppFramework.Native, embraceJson.decodeFromString(AppFrameworkSerializer, "1"))
        assertEquals(AppFramework.ReactNative, embraceJson.decodeFromString(AppFrameworkSerializer, "2"))
        assertEquals(AppFramework.Unity, embraceJson.decodeFromString(AppFrameworkSerializer, "3"))
        assertEquals(AppFramework.Flutter, embraceJson.decodeFromString(AppFrameworkSerializer, "4"))
    }

    @Test
    fun `decodes unknown integer value as null`() {
        assertNull(embraceJson.decodeFromString(AppFrameworkSerializer, "999"))
    }
}
