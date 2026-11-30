package io.embrace.android.embracesdk.internal.instrumentation.network

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.fakes.behavior.FakeNetworkBehavior
import io.embrace.android.embracesdk.fakes.createNetworkBehavior
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.config.remote.NetworkCaptureRuleRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.semconv.EmbNetworkCapturedRequestAttributes
import io.opentelemetry.kotlin.semconv.HttpAttributes
import io.opentelemetry.kotlin.semconv.UrlAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class NetworkCaptureDataSourceTest {

    private lateinit var cfg: RemoteConfig
    private lateinit var configService: FakeConfigService
    private lateinit var args: FakeInstrumentationArgs
    private lateinit var destination: FakeTelemetryDestination
    private val networkCaptureData = HttpNetworkRequest.HttpRequestBody(null, null, null, null, null, null)

    @Before
    fun setUp() {
        cfg = RemoteConfig()
        configService = FakeConfigService(
            networkBehavior = createNetworkBehavior(remoteCfg = cfg),
        )
    }

    @Test
    fun testUrlMatch() {
        val regex = "httpbin.org/*".toRegex()
        val url = "https://httpbin.org/get"
        assertTrue(regex.containsMatchIn(url))
    }

    @Test
    fun `test no capture rules`() {
        val result = getService().getNetworkCaptureRules("url", "GET")
        assertEquals(0, result.size)
    }

    @Test
    fun `test no capture for URL`() {
        val rule = getDefaultRule()
        cfg = RemoteConfig(networkCaptureRules = setOf(rule))
        val result = getService().getNetworkCaptureRules("url", "GET")
        assertEquals(0, result.size)
    }

    @Test
    fun `test capture rule doesn't capture Embrace endpoints`() {
        val rule = getDefaultRule(urlRegex = "https://a-abcde.data.emb-api.com/v2")
        cfg = RemoteConfig(networkCaptureRules = setOf(rule))
        val result = getService().getNetworkCaptureRules("https://a-abcde.data.emb-api.com/v2/spans", "GET")
        assertEquals(0, result.size)
    }

    @Test
    fun `malformed url regex is ignored`() {
        val badRule = getDefaultRule(id = "bad", urlRegex = "embrace.io/(")
        val goodRule = getDefaultRule(id = "good")
        cfg = RemoteConfig(networkCaptureRules = setOf(badRule, goodRule))
        val result = getService().getNetworkCaptureRules("https://embrace.io/changelog", "GET")
        assertEquals(setOf(goodRule), result)
    }

    @Test
    fun `test capture rule expires in`() {
        val rule = getDefaultRule(expiresIn = 0)
        cfg = RemoteConfig(networkCaptureRules = setOf(rule))
        val result = getService().getNetworkCaptureRules("https://embrace.io/changelog", "GET")
        assertEquals(0, result.size)
    }

    @Test
    fun `test capture rule expires once now passes delivery time plus expiresIn`() {
        val clock = FakeClock()
        val rule = getDefaultRule(expiresIn = 1) // 1 second
        cfg = RemoteConfig(networkCaptureRules = setOf(rule))
        configService = FakeConfigService(
            networkBehavior = createNetworkBehavior(remoteCfg = cfg, configDeliveredAt = clock.now()),
        )
        args = FakeInstrumentationArgs(
            configService = configService,
            clock = clock,
        )
        val dataSource = NetworkCaptureDataSourceImpl(args)

        // still within the window: now == deliveredAt
        assertEquals(1, dataSource.getNetworkCaptureRules("https://embrace.io/changelog", "GET").size)

        // advance past deliveredAt + expiresIn
        clock.tick(1001)
        assertEquals(0, dataSource.getNetworkCaptureRules("https://embrace.io/changelog", "GET").size)
    }

    @Test
    fun `test capture rule stays valid across a simulated relaunch with no new fetch`() {
        val clock = FakeClock()
        val rule = getDefaultRule(expiresIn = 1) // 1 second
        cfg = RemoteConfig(networkCaptureRules = setOf(rule))
        val deliveredAt = clock.now()

        // first "launch": config was just delivered
        configService = FakeConfigService(
            networkBehavior = createNetworkBehavior(remoteCfg = cfg, configDeliveredAt = deliveredAt),
        )
        args = FakeInstrumentationArgs(
            configService = configService,
            clock = clock,
        )
        assertEquals(1, NetworkCaptureDataSourceImpl(args).getNetworkCaptureRules("https://embrace.io/changelog", "GET").size)

        // simulate a relaunch shortly after: the same cached config is reloaded, so deliveredAt is
        // unchanged even though a fresh NetworkBehaviorImpl/data source instance is created.
        clock.tick(500)
        configService = FakeConfigService(
            networkBehavior = createNetworkBehavior(remoteCfg = cfg, configDeliveredAt = deliveredAt),
        )
        args = FakeInstrumentationArgs(
            configService = configService,
            clock = clock,
        )
        assertEquals(1, NetworkCaptureDataSourceImpl(args).getNetworkCaptureRules("https://embrace.io/changelog", "GET").size)
    }

    @Test
    fun `test capture rule maxCount discount 1`() {
        val rule = getDefaultRule()
        cfg = RemoteConfig(networkCaptureRules = setOf(rule))
        val service = getService()

        val result = service.getNetworkCaptureRules("https://embrace.io/changelog", "GET")
        assertEquals(1, result.size)
        args.networkCaptureRuleStore.counts[rule.id] = 0
        val emptyRule = service.getNetworkCaptureRules("https://embrace.io/changelog", "GET")
        assertEquals(0, emptyRule.size)
    }

    @Test
    fun `test capture rule maxCount is over`() {
        val rule = getDefaultRule()
        cfg = RemoteConfig(networkCaptureRules = setOf(rule))
        val service = getService()
        args.networkCaptureRuleStore.counts[rule.id] = 0
        val emptyRule = service.getNetworkCaptureRules("https://embrace.io/changelog", "GET")
        assertEquals(0, emptyRule.size)
    }

    @Test
    fun `test capture rule with zero maxCount never applies`() {
        cfg = RemoteConfig(networkCaptureRules = setOf(getDefaultRule(maxCount = 0)))
        val result = getService().getNetworkCaptureRules("https://embrace.io/changelog", "GET")
        assertEquals(0, result.size)
    }

    @Test
    fun `test capture rule matches URL and method `() {
        val rule = getDefaultRule()
        cfg = RemoteConfig(networkCaptureRules = setOf(rule))
        val result = getService().getNetworkCaptureRules("https://embrace.io/changelog", "GET")
        assertTrue(result.isNotEmpty())
    }

    @Test
    fun `test capture rule doesnt match URL and method `() {
        val rule = getDefaultRule(
            method = "POST",
        )
        cfg = RemoteConfig(networkCaptureRules = setOf(rule))
        val result = getService().getNetworkCaptureRules("https://embrace.io/changelog", "GET")
        assertTrue(result.isEmpty())
    }

    @Test
    fun `test capture rule duration`() {
        // capture calls that exceeds 5000ms
        val rule = getDefaultRule(duration = 5000)
        cfg = RemoteConfig(networkCaptureRules = setOf(rule))

        val service = getService()
        // duration = 2000ms shouldn't be captured
        service.recordNetworkRequest(
            HttpNetworkRequest(
                url = "https://embrace.io/changelog",
                httpMethod = "GET",
                statusCode = 200,
                startTime = 0,
                endTime = 2000,
                body = networkCaptureData,
            ),
        )
        assertEquals(0, destination.logEvents.size)

        // duration = 6000ms should be captured
        service.recordNetworkRequest(
            HttpNetworkRequest(
                url = "https://embrace.io/changelog",
                httpMethod = "GET",
                statusCode = 200,
                startTime = 0,
                endTime = 6000,
                body = networkCaptureData,
            ),
        )
        assertEquals(1, destination.logEvents.size)
    }

    @Test
    fun `test capture rule status codes `() {
        val rule = getDefaultRule(statusCodes = setOf(200, 404))
        cfg = RemoteConfig(networkCaptureRules = setOf(rule))

        val service = getService()
        service.recordNetworkRequest(
            HttpNetworkRequest(

                url = "https://embrace.io/changelog",
                httpMethod = "GET",
                statusCode = 200,
                startTime = 0,
                endTime = 2000,
                body = networkCaptureData,
            ),
        )
        assertEquals(1, destination.logEvents.size)

        service.recordNetworkRequest(
            HttpNetworkRequest(
                url = "https://embrace.io/changelog",
                httpMethod = "GET",
                statusCode = 404,
                startTime = 0,
                endTime = 2000,
                body = networkCaptureData,
            ),
        )
        assertEquals(2, destination.logEvents.size)

        service.recordNetworkRequest(
            HttpNetworkRequest(
                url = "https://embrace.io/changelog",
                httpMethod = "GET",
                statusCode = 500,
                startTime = 0,
                endTime = 2000,
                body = networkCaptureData,
            ),
        )
        assertEquals(2, destination.logEvents.size)
    }

    @Test
    fun `test network capture is sent as log`() {
        val dataSource = getService()
        val capturedCall = fakeNetworkCapturedCall()
        dataSource.logNetworkCapturedCall(capturedCall)

        assertEquals(1, destination.logEvents.size)
        val log = destination.logEvents[0]
        assertEquals(SchemaType.NetworkCapturedRequest::class.java, log.schemaType.javaClass)
        assertEquals(100L, capturedCall.duration)
        assertEquals(1713453000L, capturedCall.endTime)
        assertEquals("GET", capturedCall.httpMethod)
        assertEquals("httpbin.*", capturedCall.matchedUrl)
        assertEquals("body", capturedCall.requestBody)
        assertEquals(10, capturedCall.requestBodySize)
        assertEquals("id", capturedCall.networkId)
        assertEquals("query", capturedCall.requestQuery)
        assertEquals(mapOf("query-header" to "value"), capturedCall.requestQueryHeaders)
        assertEquals(5, capturedCall.requestSize)
        assertEquals("response", capturedCall.responseBody)
        assertEquals(8, capturedCall.responseBodySize)
        assertEquals(mapOf("response-header" to "value"), capturedCall.responseHeaders)
        assertEquals(300, capturedCall.responseSize)
        assertEquals(200, capturedCall.responseStatus)
        assertEquals("fake-user-session-id", capturedCall.userSessionId)
        assertEquals("fake-session-part-id", capturedCall.sessionPartId)
        assertEquals(1713452000L, capturedCall.startTime)
        assertEquals("https://httpbin.org/get", capturedCall.url)
        assertEquals("", capturedCall.errorMessage)
        assertEquals("encrypted-payload", capturedCall.encryptedPayload)

        val attrs = log.schemaType.attributes()
        assertEquals(10, attrs[HttpAttributes.HTTP_REQUEST_BODY_SIZE])
        assertEquals(8, attrs[HttpAttributes.HTTP_RESPONSE_BODY_SIZE])
        assertEquals(200, attrs[HttpAttributes.HTTP_RESPONSE_STATUS_CODE])
    }

    @Test
    fun `network body is encrypted into a single opaque attribute with no plaintext content when encryption enabled`() {
        configService = FakeConfigService(
            networkBehavior = FakeNetworkBehavior(
                rules = setOf(getDefaultRule()),
                captureBodyEncryptionEnabled = true,
                publicKey = fakeNetworkBodyPublicKey,
            ),
        )
        args = FakeInstrumentationArgs(
            configService = configService,
        )
        destination = args.destination

        NetworkCaptureDataSourceImpl(args, jvmEncryptionManager()).recordNetworkRequest(
            HttpNetworkRequest(
                url = "https://embrace.io/changelog",
                httpMethod = "GET",
                statusCode = 200,
                startTime = 0,
                endTime = 1000,
                body = HttpNetworkRequest.HttpRequestBody(
                    requestHeaders = mapOf("req-header" to "value"),
                    requestQueryParams = "trackMe=noooooo",
                    capturedRequestBody = "request-body-plaintext".toByteArray(),
                    responseHeaders = mapOf("res-header" to "value"),
                    capturedResponseBody = "response-body-plaintext".toByteArray(),
                    dataCaptureErrorMessage = null,
                ),
            ),
        )

        assertEquals(1, destination.logEvents.size)
        val attrs = destination.logEvents[0].schemaType.attributes()
        assertFalse(checkNotNull(attrs[EmbNetworkCapturedRequestAttributes.ENCRYPTED_PAYLOAD]).toString().isBlank())
        assertNull(attrs[EmbNetworkCapturedRequestAttributes.REQUEST_BODY])
        assertNull(attrs[EmbNetworkCapturedRequestAttributes.RESPONSE_BODY])
        assertNull(attrs[EmbNetworkCapturedRequestAttributes.REQUEST_QUERY])
        assertNull(attrs[EmbNetworkCapturedRequestAttributes.URL])
        assertNull(attrs[HttpAttributes.HTTP_REQUEST_BODY_SIZE])
        assertNull(attrs[HttpAttributes.HTTP_RESPONSE_BODY_SIZE])
        assertNull(attrs[HttpAttributes.HTTP_RESPONSE_STATUS_CODE])
    }

    @Test
    fun `encryption failure tracks an sdk error and logs nothing`() {
        configService = FakeConfigService(
            networkBehavior = FakeNetworkBehavior(
                rules = setOf(getDefaultRule()),
                captureBodyEncryptionEnabled = true,
                publicKey = "12345",
            ),
        )
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        args = FakeInstrumentationArgs(
            configService = configService,
            errorHandler = errorHandler,
        )
        destination = args.destination

        NetworkCaptureDataSourceImpl(args, jvmEncryptionManager()).recordNetworkRequest(
            fakeRequest("https://embrace.io/changelog"),
        )

        assertEquals(0, destination.logEvents.size)
        assertEquals(SdkErrorType.NetworkCaptureEncryptFail.toString(), errorHandler.sdkErrorMessages.single().msg)
    }

    @Test
    fun `test telemetry tracked when network body is truncated`() {
        cfg = RemoteConfig(networkCaptureRules = setOf(getDefaultRule(maxSize = 2)))
        val telemetryService = FakeInternalTelemetryService()
        configService = FakeConfigService(networkBehavior = createNetworkBehavior(remoteCfg = cfg))
        args = FakeInstrumentationArgs(
            configService = configService,
            telemetryService = telemetryService,
        )

        val largeBody = ByteArray(3) { 'a'.code.toByte() }
        NetworkCaptureDataSourceImpl(args).recordNetworkRequest(
            HttpNetworkRequest(
                url = "https://embrace.io/changelog",
                httpMethod = "GET",
                statusCode = 200,
                startTime = 0,
                endTime = 1000,
                body = HttpNetworkRequest.HttpRequestBody(null, null, largeBody, null, largeBody, null),
            ),
        )

        assertEquals(2, telemetryService.appliedLimits.size)
        assertEquals("network_body", telemetryService.appliedLimits[0].first)
        assertEquals(AppliedLimitType.TRUNCATE_STRING, telemetryService.appliedLimits[0].second)
        assertEquals("network_body", telemetryService.appliedLimits[1].first)
        assertEquals(AppliedLimitType.TRUNCATE_STRING, telemetryService.appliedLimits[1].second)
    }

    @Test
    fun `first configured matching rule wins`() {
        val firstRule = getDefaultRule(id = "first", urlRegex = "embrace.io/*", maxSize = 2)
        val secondRule = getDefaultRule(id = "second", urlRegex = "embrace.io/change*", maxSize = 5)
        cfg = RemoteConfig(networkCaptureRules = setOf(firstRule, secondRule))
        val service = getService()

        service.recordNetworkRequest(
            HttpNetworkRequest(
                url = "https://embrace.io/changelog",
                httpMethod = "GET",
                statusCode = 200,
                startTime = 0,
                endTime = 1000,
                body = HttpNetworkRequest.HttpRequestBody(
                    requestHeaders = null,
                    requestQueryParams = null,
                    capturedRequestBody = null,
                    responseHeaders = null,
                    capturedResponseBody = "abcdefgh".toByteArray(),
                    dataCaptureErrorMessage = null,
                ),
            ),
        )

        assertEquals(1, destination.logEvents.size)
        val attrs = destination.logEvents[0].schemaType.attributes()
        assertEquals("ab", attrs[EmbNetworkCapturedRequestAttributes.RESPONSE_BODY])
        assertEquals(firstRule.urlRegex, attrs[UrlAttributes.URL_FULL])
        assertEquals(
            firstRule.maxCount - 1,
            args.networkCaptureRuleStore.counts[firstRule.id],
        )
        assertNull(args.networkCaptureRuleStore.counts[secondRule.id])
    }

    @Test
    fun `zero rules performs no capture`() {
        val service = getService()

        assertFalse(service.shouldCaptureNetworkBody("https://embrace.io/changelog", "GET"))
        service.recordNetworkRequest(
            HttpNetworkRequest(
                url = "https://embrace.io/changelog",
                httpMethod = "GET",
                statusCode = 200,
                startTime = 0,
                endTime = 1000,
                body = networkCaptureData,
            ),
        )
        assertEquals(0, destination.logEvents.size)
    }

    @Test
    fun `updated rules are applied after a config change`() {
        val originalRule = getDefaultRule(id = "original", urlRegex = "embrace.io/*")
        cfg = RemoteConfig(networkCaptureRules = setOf(originalRule))
        val service = getService()

        service.recordNetworkRequest(fakeRequest("https://embrace.io/changelog"))
        assertEquals(1, destination.logEvents.size)
        assertEquals(originalRule.urlRegex, destination.logEvents[0].schemaType.attributes()[UrlAttributes.URL_FULL])

        val updatedRule = getDefaultRule(id = "updated", urlRegex = "httpbin.org/*")
        configService.networkBehavior = createNetworkBehavior(
            remoteCfg = RemoteConfig(networkCaptureRules = setOf(updatedRule)),
        )

        service.recordNetworkRequest(fakeRequest("https://embrace.io/changelog"))
        assertEquals(1, destination.logEvents.size)
        assertFalse(service.shouldCaptureNetworkBody("https://embrace.io/changelog", "GET"))

        service.recordNetworkRequest(fakeRequest("https://httpbin.org/get"))
        assertEquals(2, destination.logEvents.size)
        assertEquals(updatedRule.urlRegex, destination.logEvents[1].schemaType.attributes()[UrlAttributes.URL_FULL])
    }

    private fun fakeRequest(url: String) = HttpNetworkRequest(
        url = url,
        httpMethod = "GET",
        statusCode = 200,
        startTime = 0,
        endTime = 1000,
        body = networkCaptureData,
    )

    private fun getService(): NetworkCaptureDataSourceImpl {
        configService = FakeConfigService(
            networkBehavior = createNetworkBehavior(remoteCfg = cfg),
        )
        args = FakeInstrumentationArgs(
            configService = configService,
        )
        destination = args.destination
        return NetworkCaptureDataSourceImpl(args)
    }

    private fun getDefaultRule(
        id: String = "123",
        duration: Long = 0,
        expiresIn: Long = 123,
        method: String = "GET, POST",
        maxSize: Long = 102400L,
        maxCount: Int = 5,
        statusCodes: Set<Int> = setOf(200, 404),
        urlRegex: String = "embrace.io/*",
    ) =
        NetworkCaptureRuleRemoteConfig(
            id = id,
            duration = duration,
            method = method,
            urlRegex = urlRegex,
            expiresIn = expiresIn,
            maxSize = maxSize,
            maxCount = maxCount,
            statusCodes = statusCodes,
        )

    private val fakeNetworkBodyPublicKey: String =
        "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAuAZAv5tzK9Ab/DsVpNaY\n" +
            "iuslKQsOHjz4N4haZLT8VaVIrlVjtkd5nPrVgEKStQf6PKnQ+1C0Tp069b6aPUkG\n" +
            "22UL96nCKQ1eCIwRUT+Da7ac2YVuL21+HTs1KxLEWgN7qGy1uYNonrpsiY3XqzDv\n" +
            "YMo65oFzbBV+yctuGHDFaulULJiLL8cE3/Rg3T0RfHK+C5/PqC8FBj6kn3FP9FZJ\n" +
            "M4cty3nzbNWknj8r7+ikmOwma6CHEZz2u1gwPhIchNxNKuUF+4vxcBre9V/96LYO\n" +
            "jSOGSDJmJN6ehUJjUpu7YSuGCki8YoLHAyoD/mYy7N/hYSeZwHiNjM+r44lZHNQT\n" +
            "pwIDAQAB"
}
