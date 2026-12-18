package io.embrace.android.embracesdk.internal.instrumentation.network

import io.embrace.android.embracesdk.internal.arch.SessionPartEndListener
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.utils.NetworkUtils
import io.embrace.android.embracesdk.internal.utils.NetworkUtils.stripUrl
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import io.opentelemetry.kotlin.semconv.HttpAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class NetworkRequestDataSourceTest {
    private lateinit var harness: NetworkRequestDataSourceTestHarness

    @Before
    fun setUp() {
        harness = NetworkRequestDataSourceTestHarness()
    }

    @Test
    fun `multiple network requests are recorded to the span service correctly`() {
        val firstUrl = "https://www.example1.com/api?foo=bar"
        logNetworkRequest(url = firstUrl)
        logNetworkRequest(
            url = "https://www.example2.com",
            startTime = 200,
            endTime = 300,
            statusCode = 404,
        )
        logNetworkRequest(
            url = "https://www.example3.com",
            startTime = 300,
            endTime = 400,
            statusCode = 500,
        )
        logNetworkRequest(
            url = "https://www.example4.com",
            startTime = 400,
            endTime = 500,
            statusCode = 203,
        )
        harness.dataSource.recordNetworkRequest(
            HttpNetworkRequest(
                url = "https://www.example5.com",
                httpMethod = "GET",
                startTime = 600L,
                endTime = 650L,
                errorType = "RuntimeException",
                errorMessage = "",
            ),
        )

        harness.args.destination.createdSpans

        val expectedSpanName = "GET "
        val spans = harness.getNetworkSpans()
        assertEquals(5, spans.size)

        val strippedFirstUrl = stripUrl(firstUrl)
        val requestSpans = spans.associateBy { it.attributes["url.full"] }
        harness.assertNetworkRequest(
            spanToken = requestSpans[strippedFirstUrl],
            expectedName = "GET /api",
            expectedStartTimeMs = 100L,
            expectedEndTimeMs = 200L,
        )
        harness.assertNetworkRequest(
            spanToken = requestSpans["https://www.example2.com"],
            expectedName = expectedSpanName,
            expectedStartTimeMs = 200L,
            expectedEndTimeMs = 300L,
            expectedErrorCode = ErrorCodeAttribute.Failure,
        )
        harness.assertNetworkRequest(
            spanToken = requestSpans["https://www.example3.com"],
            expectedName = expectedSpanName,
            expectedStartTimeMs = 300L,
            expectedEndTimeMs = 400L,
            expectedErrorCode = ErrorCodeAttribute.Failure,
        )
        harness.assertNetworkRequest(
            spanToken = requestSpans["https://www.example4.com"],
            expectedName = expectedSpanName,
            expectedStartTimeMs = 400L,
            expectedEndTimeMs = 500L,
        )
        harness.assertNetworkRequest(
            spanToken = requestSpans["https://www.example5.com"],
            expectedName = expectedSpanName,
            expectedStartTimeMs = 600L,
            expectedEndTimeMs = 650L,
            expectedErrorCode = ErrorCodeAttribute.Failure,
        )
    }

    @Test
    fun `network requests are not recorded if the URL domain is invalid`() {
        logNetworkRequest("https://examplecom", 100, 200)
        assertTrue(harness.getNetworkSpans().isEmpty())
    }

    @Test
    fun `invalid network requests are not recorded`() {
        listOf("", "file:///path", "dns:///example.com:443", "grpc://my-service/path").forEach {
            logNetworkRequest(url = it)
        }
        logNetworkRequest(url = "https://example.com", startTime = 100, endTime = 100)
        logNetworkRequest(url = "https://example.com", startTime = 100, endTime = 99)
        assertTrue(harness.getNetworkSpans().isEmpty())
    }

    @Test
    fun `requests with any URL scheme are recorded`() {
        val urls = listOf(
            "https://example.com/pkg.Greeter/SayHello",
            "grpc://example.com:50051/pkg.Greeter/SayHello",
            "grpcs://example.com/pkg.Greeter/SayHello",
            "HTTPS://example.com/pkg.Greeter/SayHello",
            "ftp://example.com/pkg.Greeter/SayHello",
            "example.com:443/pkg.Greeter/SayHello",
        )
        urls.forEach { logNetworkRequest(url = it) }

        val spans = harness.getNetworkSpans()
        assertEquals(urls, spans.map { it.attributes["url.full"] })
        assertEquals(List(5) { "GET /pkg.Greeter/SayHello" }, spans.take(5).map { it.name })
    }

    @Test
    fun `requests to a domain, IP address or localhost are recorded`() {
        val urls = listOf(
            "https://api.example.com/path",
            "http://10.0.2.2:8080/path",
            "http://[::1]:8080/path",
            "http://localhost:8080/path",
            "grpc://localhost:50051/path",
            "localhost:50051/path",
        )
        urls.forEach { logNetworkRequest(url = it) }
        assertEquals(urls, harness.getNetworkSpans().map { it.attributes["url.full"] })
    }

    @Test
    fun `any status code is recorded`() {
        listOf(-1, 0, 50, 999, 1000).forEach {
            logNetworkRequest(url = "https://example.com", statusCode = it)
        }
        assertEquals(
            listOf("-1", "0", "50", "999", "1000"),
            harness.getNetworkSpans().map { it.attributes[HttpAttributes.HTTP_RESPONSE_STATUS_CODE].toString() },
        )
    }

    @Test
    fun `network requests are not recorded if the domain count limiter does not allow it`() {
        harness.domainCountLimiter.canLog = false
        logNetworkRequest("https://www.example.com", 100, 200)
        assertTrue(harness.getNetworkSpans().isEmpty())
    }

    @Test
    fun `applied limit is tracked when domain count limiter does not allow logging`() {
        harness.domainCountLimiter.canLog = false
        logNetworkRequest(url = "https://www.example.com")
        assertEquals("network_request" to AppliedLimitType.Drop, harness.telemetryService.appliedLimits.first())
    }

    @Test
    fun `network requests with the same start time will be recorded each time`() {
        val startTime = 99L
        val endTime = 300L

        repeat(2) {
            logNetworkRequest(url = "https://embrace.io", startTime = startTime, endTime = endTime)
        }

        assertEquals(2, harness.getNetworkSpans().size)
    }

    @Test
    fun `URL parameters will be truncated`() {
        val url = "https://www.example1.com/a?b=c"
        logNetworkRequest(url = url)

        with(checkNotNull(harness.getNetworkSpans().single())) {
            assertEquals(
                NetworkUtils.stripUrl(url),
                attributes["url.full"],
            )
        }
    }

    @Test
    fun `URLs in the error message are stripped`() {
        harness.dataSource.recordNetworkRequest(
            HttpNetworkRequest(
                url = "https://www.example.com/api",
                httpMethod = "GET",
                startTime = 100L,
                endTime = 200L,
                errorType = "java.io.IOException",
                errorMessage = "unexpected end of stream on https://u:p@www.example.com/api?token=abc",
            ),
        )

        assertEquals(
            "unexpected end of stream on https://www.example.com/api",
            harness.getNetworkSpans().single().attributes[ExceptionAttributes.EXCEPTION_MESSAGE],
        )
    }

    @Test
    fun `a registered modifier alters the recorded url and method`() {
        harness.args.httpRequestInfoModifierChain.add {
            it.url = "https://redacted.com/api"
            it.httpMethod = "POST"
        }
        logNetworkRequest(url = "https://secret.com/api?token=abc")

        with(checkNotNull(harness.getNetworkSpans().single())) {
            assertEquals("https://redacted.com/api", attributes["url.full"])
            assertEquals("POST", attributes[HttpAttributes.HTTP_REQUEST_METHOD])
            assertEquals("POST /api", name)
        }
    }

    @Test
    fun `the modified url is used for the domain enablement check`() {
        harness.args.httpRequestInfoModifierChain.add { it.url = "examplecom" }
        logNetworkRequest(url = "https://www.example.com/api")
        // the modified url has no parseable domain, so nothing is recorded
        assertTrue(harness.getNetworkSpans().isEmpty())
    }

    @Test
    fun `startRequest propagates the timeout onto the span`() {
        val id = harness.dataSource.startRequest(
            RequestStartData(
                url = "https://www.example.com/api",
                httpMethod = "GET",
                sdkClockStartTime = 100L,
                timeoutMs = 30_000L,
            ),
        )
        assertNotNull(id)
        assertEquals(30_000L, harness.getNetworkSpans().single().timeoutMs)
    }

    @Test
    fun `onPreSessionEnd prunes requests whose span was stopped by the sweep`() {
        val id = checkNotNull(
            harness.dataSource.startRequest(
                RequestStartData(
                    url = "https://www.example.com/api",
                    httpMethod = "GET",
                    sdkClockStartTime = 100L,
                    timeoutMs = 1000L,
                ),
            ),
        ).id
        val span = harness.getNetworkSpans().single()

        // timeout sweep stopps span at its deadline
        span.stop(1100L, ErrorCodeAttribute.Failure)
        assertFalse(span.isRecording())

        (harness.dataSource as SessionPartEndListener).onPreSessionEnd()

        // late endRequest is a no-op and does not touch the stopped span
        harness.dataSource.endRequest(
            RequestEndData(
                id = id,
                url = "https://www.example.com/api",
                sdkClockStartTime = 100L,
                sdkClockEndTime = 2000L,
                statusCode = 200,
            ),
        )
        assertEquals(1100L, span.endTimeMs)
        assertEquals(ErrorCodeAttribute.Failure, span.errorCode)
    }

    @Test
    fun `onPreSessionEnd retains still-recording requests`() {
        val id = checkNotNull(
            harness.dataSource.startRequest(
                RequestStartData(
                    url = "https://www.example.com/api",
                    httpMethod = "GET",
                    sdkClockStartTime = 100L,
                    timeoutMs = 1000L,
                ),
            ),
        ).id
        val span = harness.getNetworkSpans().single()
        assertTrue(span.isRecording())

        (harness.dataSource as SessionPartEndListener).onPreSessionEnd()

        // request still in-flight so can be ended normally
        harness.dataSource.endRequest(
            RequestEndData(
                id = id,
                url = "https://www.example.com/api",
                sdkClockStartTime = 100L,
                sdkClockEndTime = 2000L,
                statusCode = 200,
            ),
        )
        assertEquals(2000L, span.endTimeMs)
    }

    private fun logNetworkRequest(
        url: String,
        startTime: Long = 100,
        endTime: Long = 200,
        statusCode: Int = 200,
        body: HttpNetworkRequest.HttpRequestBody? = null,
    ) {
        harness.dataSource.recordNetworkRequest(
            HttpNetworkRequest(
                url = url,
                httpMethod = "GET",
                startTime = startTime,
                endTime = endTime,
                bytesSent = 100L,
                bytesReceived = 1000L,
                statusCode = statusCode,
                body = body,
            ),
        )
    }
}
