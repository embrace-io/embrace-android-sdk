package io.embrace.android.embracesdk.internal.network

import io.embrace.android.embracesdk.network.http.HttpMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Red-team tests for the network request DSL (C8, cases 3.N3 and 3.N9).
 * Belongs at embrace-android-sdk/src/test/kotlin/io/embrace/android/embracesdk/internal/network/.
 */
internal class RedTeamNetworkRequestDslTest {

    // 3.N3: NetworkRequestDsl KDoc: "Only the last of these calls is kept."
    @Test
    fun `C8 3_N3 a second completed call does not keep the byte counts of the first`() {
        val request = EmbraceNetworkRequestDsl(URL, HttpMethod.Get, 1000L, 2000L).apply {
            completed(200) {
                bytesSent = 5
                bytesReceived = 6
            }
            completed(500)
        }.build()

        assertEquals(500, request?.responseCode)
        assertNull("bytesSent of the replaced completed() call is kept", request?.bytesSent)
        assertNull("bytesReceived of the replaced completed() call is kept", request?.bytesReceived)
    }

    // 3.N9: incomplete with empty strings still has an outcome, so it is recorded.
    @Test
    fun `C8 3_N9 incomplete with empty error type and message builds a request`() {
        val request = EmbraceNetworkRequestDsl(URL, HttpMethod.Get, 1000L, 2000L).apply {
            incomplete("", "")
        }.build()

        assertEquals("", request?.errorType)
        assertEquals("", request?.errorMessage)
        assertNull(request?.responseCode)
    }

    private companion object {
        const val URL = "https://embrace.io/path"
    }
}
