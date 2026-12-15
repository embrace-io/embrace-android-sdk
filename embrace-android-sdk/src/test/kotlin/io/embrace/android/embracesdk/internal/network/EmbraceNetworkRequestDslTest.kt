package io.embrace.android.embracesdk.internal.network

import io.embrace.android.embracesdk.internal.instrumentation.network.DefaultTraceparentGenerator
import io.embrace.android.embracesdk.network.http.HttpMethod
import io.embrace.android.embracesdk.network.http.NetworkCaptureInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private const val URL = "http://google.com"
private const val START_TIME = 1600000000000
private const val END_TIME = 1600000000243
private const val BYTES_SENT = 509L
private const val BYTES_RECEIVED = 210L
private const val RESPONSE_CODE = 304
private const val TRACE_ID = "trace-id"
private const val ERR_TYPE = "err_type"
private const val ERR_MSG = "err_msg"
private val traceParent = DefaultTraceparentGenerator.generateW3cTraceparent()

internal class EmbraceNetworkRequestDslTest {

    @Test
    fun `a request with only required properties and an outcome leaves the rest null`() {
        val request = buildRequest { incomplete(ERR_TYPE, ERR_MSG) }
        assertEquals(URL, request.url)
        assertEquals("GET", request.httpMethod)
        assertEquals(START_TIME, request.startTime)
        assertEquals(END_TIME, request.endTime)
        assertNull(request.bytesSent)
        assertNull(request.bytesReceived)
        assertNull(request.responseCode)
        assertNull(request.traceId)
        assertNull(request.w3cTraceparent)
        assertNull(request.networkCaptureData)
    }

    @Test
    fun `a completed request keeps every property set`() {
        val captureData = object : NetworkCaptureInfo {
            override val requestHeaders: Map<String, String>? = null
            override val requestQueryParams: String? = null
            override val capturedRequestBody: ByteArray? = null
            override val responseHeaders: Map<String, String>? = null
            override val capturedResponseBody: ByteArray? = null
        }
        val request = buildRequest(HttpMethod.Patch) {
            traceId = TRACE_ID
            w3cTraceparent = traceParent
            networkCaptureInfo = captureData
            completed(RESPONSE_CODE) {
                bytesSent = BYTES_SENT
                bytesReceived = BYTES_RECEIVED
            }
        }
        assertEquals("PATCH", request.httpMethod)
        assertEquals(BYTES_SENT, request.bytesSent)
        assertEquals(BYTES_RECEIVED, request.bytesReceived)
        assertEquals(RESPONSE_CODE, request.responseCode)
        assertEquals(TRACE_ID, request.traceId)
        assertEquals(traceParent, request.w3cTraceparent)
        assertEquals(captureData, request.networkCaptureData)
        assertNull(request.errorType)
        assertNull(request.errorMessage)
    }

    @Test
    fun `an incomplete request keeps the error type and message`() {
        val request = buildRequest { incomplete("IOException", "timeout") }
        assertEquals("IOException", request.errorType)
        assertEquals("timeout", request.errorMessage)
        assertNull(request.responseCode)
    }

    @Test
    fun `an incomplete request with an empty error type and message still builds`() {
        val request = buildRequest { incomplete("", "") }
        assertEquals("", request.errorType)
        assertEquals("", request.errorMessage)
        assertNull(request.responseCode)
    }

    @Test
    fun `a request with neither completed nor incomplete builds nothing`() {
        val dsl = EmbraceNetworkRequestDsl(URL, HttpMethod.Get, START_TIME, END_TIME).apply {
            traceId = TRACE_ID
            w3cTraceparent = traceParent
        }
        assertNull(dsl.build())
    }

    @Test
    fun `only the last of completed and incomplete is kept`() {
        val incomplete = buildRequest {
            completed(RESPONSE_CODE) {
                bytesSent = BYTES_SENT
                bytesReceived = BYTES_RECEIVED
            }
            incomplete(ERR_TYPE, ERR_MSG)
        }
        assertEquals(ERR_TYPE, incomplete.errorType)
        assertEquals(ERR_MSG, incomplete.errorMessage)
        assertNull(incomplete.responseCode)
        assertNull(incomplete.bytesSent)
        assertNull(incomplete.bytesReceived)

        val completed = buildRequest {
            incomplete(ERR_TYPE, ERR_MSG)
            completed(RESPONSE_CODE)
        }
        assertEquals(RESPONSE_CODE, completed.responseCode)
        assertNull(completed.errorType)
        assertNull(completed.errorMessage)
    }

    @Test
    fun `only the last completed call is kept`() {
        val request = buildRequest {
            completed(200) {
                bytesSent = BYTES_SENT
                bytesReceived = BYTES_RECEIVED
            }
            completed(500)
        }
        assertEquals(500, request.responseCode)
        assertNull(request.bytesSent)
        assertNull(request.bytesReceived)
    }

    @Test
    fun testHttpMethodFromString() {
        assertEquals(HttpMethod.Patch, HttpMethod.fromString("patch"))
        assertEquals(HttpMethod.Get, HttpMethod.fromString("PROPFIND"))
    }

    private fun buildRequest(
        httpMethod: HttpMethod = HttpMethod.Get,
        action: EmbraceNetworkRequestDsl.() -> Unit,
    ): EmbraceNetworkRequest = checkNotNull(EmbraceNetworkRequestDsl(URL, httpMethod, START_TIME, END_TIME).apply(action).build())
}
