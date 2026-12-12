package io.embrace.android.embracesdk.internal.network

import io.embrace.android.embracesdk.network.http.HttpMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Red-team reproductions. Belongs at
 * embrace-android-sdk/src/test/kotlin/io/embrace/android/embracesdk/internal/network/RedTeamNetworkRequestDslTest.kt
 */
internal class RedTeamNetworkRequestDslTest {

    private fun dsl(url: String = "https://example.com/x", start: Long = 100, end: Long = 200) =
        EmbraceNetworkRequestDsl(url, HttpMethod.Get, start, end)

    @Test
    fun `F42 a non http url is not recorded`() {
        val request = dsl(url = "ftp://example.com/file").apply { completed(200) }.build()
        assertNull("recorded url ${request?.url}", request)
    }

    @Test
    fun `F42 an end time not after the start time is not recorded`() {
        val request = dsl(start = 100, end = 100).apply { completed(200) }.build()
        assertNull("recorded ${request?.startTime}..${request?.endTime}", request)
    }

    @Test
    fun `F42 a status code outside 100 to 599 is not recorded`() {
        val request = dsl().apply { completed(50) }.build()
        assertNull("recorded status ${request?.responseCode}", request)
    }

    @Test
    fun `F42 only the last completed call counts`() {
        val request = checkNotNull(
            dsl().apply {
                completed(200) { bytesSent = 512 }
                completed(500)
            }.build()
        )
        assertEquals(500, request.responseCode)
        assertNull("bytesSent carried over", request.bytesSent)
    }
}
