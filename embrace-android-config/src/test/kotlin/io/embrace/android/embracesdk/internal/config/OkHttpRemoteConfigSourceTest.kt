package io.embrace.android.embracesdk.internal.config

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.config.FakeBaseUrlConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.source.ConfigEndpoint
import io.embrace.android.embracesdk.internal.config.source.OkHttpRemoteConfigSource
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class OkHttpRemoteConfigSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private lateinit var source: OkHttpRemoteConfigSource
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)

    private val remoteConfig = RemoteConfig(
        backgroundActivityConfig = BackgroundActivityRemoteConfig(100f),
    )
    private lateinit var configResponseBuffer: Buffer

    @Before
    fun setUp() {
        server = MockWebServer().apply {
            protocols = listOf(Protocol.HTTP_1_1, Protocol.HTTP_2)
            start()
        }
        val baseUrl = server.url("api").toString()
        client = OkHttpClient.Builder().build()

        // serialize the config response
        configResponseBuffer = Buffer()
        val gzipSink = GzipSink(configResponseBuffer).buffer()
        TestPlatformSerializer().toJson(remoteConfig, RemoteConfig.serializer(), gzipSink.outputStream())
        source = OkHttpRemoteConfigSource(
            lazyOf(client),
            TestPlatformSerializer(),
            lazyOf(
                ConfigEndpoint(
                    "deviceId",
                    "1.0.0",
                    FakeInstrumentedConfig(
                        baseUrls = FakeBaseUrlConfig(
                            configImpl = baseUrl,
                        ),
                    ),
                    "1.0.0",
                    36,
                ),
            ),
            errorHandler,
        )
    }

    @Test
    fun `test config 2xx`() {
        val (cfg, request) = executeRequest(
            MockResponse().setResponseCode(200).setBody(configResponseBuffer),
        )
        assertConfigRequestReceived(request)
        assertConfigResponseDeserialized(cfg)
    }

    @Test
    fun `test config 4xx`() {
        val (cfg, request) = executeRequest(
            MockResponse().setResponseCode(400),
        )
        assertConfigRequestReceived(request)
        assertConfigResponseNotDeserialized(cfg)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `test config 5xx`() {
        val (cfg, request) = executeRequest(
            MockResponse().setResponseCode(500),
        )
        assertConfigRequestReceived(request)
        assertConfigResponseNotDeserialized(cfg)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `test no response from server`() {
        client = client.newBuilder().callTimeout(1, TimeUnit.MILLISECONDS).build()
        val (cfg, request) = executeRequest(null)
        assertConfigRequestNotReceived(request)
        assertConfigResponseNotDeserialized(cfg)
    }

    @Test
    fun `a socket error is not tracked`() {
        server.shutdown()
        assertNull(source.getConfig())
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `malformed json is tracked`() {
        val body = Buffer()
        GzipSink(body).buffer().use { it.writeUtf8("{") }
        val (cfg, request) = executeRequest(
            MockResponse().setResponseCode(200).setBody(body),
        )
        assertConfigRequestReceived(request)
        assertConfigResponseNotDeserialized(cfg)
        assertErrorTracked(SdkErrorType.RemoteConfigParseFail)
    }

    @Test
    fun `test invalid response from server`() {
        val (cfg, request) = executeRequest(
            MockResponse().setResponseCode(200).setBody("{"),
        )
        assertConfigRequestReceived(request)
        assertConfigResponseNotDeserialized(cfg)
    }

    /**
     * A backend schema regression produces a 200 with valid gzip that cannot be deserialized. The
     * resulting SerializationException is an IllegalArgumentException, so it used to escape
     * [OkHttpRemoteConfigSource.getConfig] and cancel the caller's recurring schedule for the whole
     * process.
     */
    @Test
    fun `a schema-mismatched response does not propagate`() {
        val body = Buffer()
        GzipSink(body).buffer().use { it.writeUtf8("""{"threshold":"not-a-number"}""") }

        val (cfg, request) = executeRequest(
            MockResponse().setResponseCode(200).setBody(body),
        )
        assertConfigRequestReceived(request)
        assertConfigResponseNotDeserialized(cfg)
        assertErrorTracked(SdkErrorType.RemoteConfigParseFail)
    }

    @Test
    fun `a config over the size limit is tracked`() {
        val body = Buffer()
        GzipSink(body).buffer().use {
            it.writeUtf8("""{"threshold":1""")
            it.writeUtf8(" ".repeat(4 * 1024 * 1024))
            it.writeUtf8("""}""")
        }
        assertTrue(body.size < 100 * 1024)

        val (cfg, request) = executeRequest(
            MockResponse().setResponseCode(200).setBody(body),
        )
        assertConfigRequestReceived(request)
        assertConfigResponseNotDeserialized(cfg)
        assertErrorTracked(SdkErrorType.RemoteConfigParseFail)
    }

    @Test
    fun `a config of exactly 3 MiB decompressed parses and one byte more does not`() {
        val (atLimit, request) = executeRequest(
            MockResponse().setResponseCode(200).setBody(paddedConfig(MAX_CONFIG_BYTES)),
        )
        assertConfigRequestReceived(request)
        assertEquals(1, atLimit?.threshold)

        val (overLimit, _) = executeRequest(
            MockResponse().setResponseCode(200).setBody(paddedConfig(MAX_CONFIG_BYTES + 1)),
        )
        assertConfigResponseNotDeserialized(overLimit)
        assertErrorTracked(SdkErrorType.RemoteConfigParseFail)
    }

    @Test
    fun `test etag header respected`() {
        val etagValue = "attempt_1"
        val (cfg, request) = executeRequest(
            MockResponse().setResponseCode(200)
                .setBody(configResponseBuffer)
                .setHeader("etag", etagValue),
        )
        assertConfigRequestReceived(request)
        assertNull(request?.getHeader("If-None-Match"))
        assertConfigResponseDeserialized(cfg)

        // second request with etag
        val (secondCfg, secondRequest) = executeRequest(
            MockResponse().setResponseCode(304)
                .setHeader("etag", etagValue),
        )
        assertConfigRequestReceived(secondRequest)
        assertEquals(etagValue, secondRequest?.getHeader("If-None-Match"))
        assertConfigResponseNotDeserialized(secondCfg)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `an etag that cannot be sent as a request header is not replayed`() {
        listOf("café", "a\u0001b", "a".repeat(257)).forEach { etag ->
            executeRequest(
                MockResponse().setResponseCode(200)
                    .setBody(configResponseBuffer.copy())
                    .addHeaderLenient("etag", etag),
            )
            val (cfg, request) = executeRequest(
                MockResponse().setResponseCode(200).setBody(configResponseBuffer.copy()),
            )
            assertConfigRequestReceived(request)
            assertNull(request?.getHeader("If-None-Match"))
            assertConfigResponseDeserialized(cfg)
        }
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `a 200 without an etag clears the stored etag but a 304 without one keeps it`() {
        fun configResponse() = MockResponse().setResponseCode(200).setBody(configResponseBuffer.copy())

        server.enqueue(configResponse().setHeader("etag", "attempt_1"))
        assertEquals("attempt_1", source.getConfig()?.etag)
        assertNull(pollRequest()?.getHeader("If-None-Match"))

        server.enqueue(MockResponse().setResponseCode(304))
        assertNull(source.getConfig())
        assertEquals("attempt_1", pollRequest()?.getHeader("If-None-Match"))

        server.enqueue(configResponse())
        val response = checkNotNull(source.getConfig())
        assertConfigResponseDeserialized(response.cfg)
        assertNull(response.etag)
        assertEquals("attempt_1", pollRequest()?.getHeader("If-None-Match"))

        server.enqueue(configResponse())
        assertConfigResponseDeserialized(source.getConfig()?.cfg)
        assertNull(pollRequest()?.getHeader("If-None-Match"))
    }

    @Test
    fun `an etag on an error response does not replace the stored etag`() {
        executeRequest(
            MockResponse().setResponseCode(200)
                .setBody(configResponseBuffer)
                .setHeader("etag", "attempt_1"),
        )
        executeRequest(
            MockResponse().setResponseCode(500)
                .setHeader("etag", "attempt_2"),
        )
        val (_, request) = executeRequest(MockResponse().setResponseCode(304))
        assertConfigRequestReceived(request)
        assertEquals("attempt_1", request?.getHeader("If-None-Match"))
    }

    @Test
    fun `an etag is not stored when the response body cannot be read`() {
        assertEtagAfterUnreadableBodies(null)
    }

    @Test
    fun `an unreadable response body does not replace the stored etag`() {
        executeRequest(
            MockResponse().setResponseCode(200)
                .setBody(configResponseBuffer.copy())
                .setHeader("etag", "attempt_1"),
        )
        assertEtagAfterUnreadableBodies("attempt_1")
    }

    @Test
    fun `with two etag headers the last one is replayed without surrounding spaces`() {
        executeRequest(
            MockResponse().setResponseCode(200)
                .setBody(configResponseBuffer)
                .addHeader("etag", "first")
                .addHeaderLenient("etag", "  second  "),
        )
        val (_, request) = executeRequest(MockResponse().setResponseCode(304))
        assertEquals("second", request?.getHeader("If-None-Match"))
    }

    @Test
    fun `a 304 with an invalid etag clears the stored etag`() {
        executeRequest(
            MockResponse().setResponseCode(200)
                .setBody(configResponseBuffer.copy())
                .setHeader("etag", "attempt_1"),
        )
        val (notModified, notModifiedRequest) = executeRequest(
            MockResponse().setResponseCode(304).addHeaderLenient("etag", "café"),
        )
        assertConfigResponseNotDeserialized(notModified)
        assertEquals("attempt_1", notModifiedRequest?.getHeader("If-None-Match"))

        val (cfg, request) = executeRequest(
            MockResponse().setResponseCode(200).setBody(configResponseBuffer.copy()),
        )
        assertNull(request?.getHeader("If-None-Match"))
        assertConfigResponseDeserialized(cfg)
    }

    @Test
    fun `an initial etag that cannot be sent is dropped and the fetch retried`() {
        source.setInitialEtag("café")
        val (cfg, request) = executeRequest(
            MockResponse().setResponseCode(200).setBody(configResponseBuffer),
        )
        assertConfigRequestReceived(request)
        assertNull(request?.getHeader("If-None-Match"))
        assertConfigResponseDeserialized(cfg)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `test connection reused after non-2xx response`() {
        val etagValue = "attempt_1"
        val (_, firstRequest) = executeRequest(
            MockResponse().setResponseCode(200)
                .setBody(configResponseBuffer)
                .setHeader("etag", etagValue),
        )
        assertConfigRequestReceived(firstRequest)

        // a 304 response body must be drained/closed so the connection returns to the
        // pool and is reused by the next poll (sequenceNumber increments)
        val (_, secondRequest) = executeRequest(
            MockResponse().setResponseCode(304)
                .setHeader("etag", etagValue),
        )
        assertConfigRequestReceived(secondRequest)
        assertEquals(1, secondRequest?.sequenceNumber)
    }

    private fun assertEtagAfterUnreadableBodies(expectedEtag: String?) {
        val malformedJson = Buffer()
        GzipSink(malformedJson).buffer().use { it.writeUtf8("{") }

        listOf(
            MockResponse().setBody(malformedJson),
            MockResponse().setBody("not gzip"),
            MockResponse().setBody(paddedConfig(MAX_CONFIG_BYTES + 1)),
            MockResponse().setBody(configResponseBuffer.copy())
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        ).forEach { response ->
            val (failedCfg, _) = executeRequest(response.setResponseCode(200).setHeader("etag", "unread"))
            assertConfigResponseNotDeserialized(failedCfg)

            val (_, request) = executeRequest(MockResponse().setResponseCode(304))
            assertConfigRequestReceived(request)
            assertEquals(expectedEtag, request?.getHeader("If-None-Match"))
        }
    }

    private fun executeRequest(response: MockResponse?): Pair<RemoteConfig?, RecordedRequest?> {
        if (response == null) {
            return Pair(null, null)
        }
        server.enqueue(response)
        val cfg = source.getConfig()?.cfg
        val request = pollRequest()
        CallData(request, cfg)
        return Pair(cfg, request)
    }

    private fun assertEmbraceHeadersAdded(request: RecordedRequest?) {
        val headers = request?.headers?.toMap() ?: error("Request headers cannot be null")
        assertEquals("application/json", headers["Accept"])
        assertEquals("application/json", headers["Content-Type"])
        assertEquals("gzip", headers["Accept-Encoding"])
        assertEquals("abcde", headers["X-EM-AID"])
        assertEquals("deviceId", headers["X-EM-DID"])
    }

    private fun assertConfigRequestNotReceived(request: RecordedRequest?) {
        assertNull(request)
    }

    private fun assertConfigRequestReceived(request: RecordedRequest?) {
        checkNotNull(request)
        assertEmbraceHeadersAdded(request)
        val requestUrl = request.requestUrl?.toUrl() ?: error("Request URL cannot be null")
        assertEquals("/api/v2/config", requestUrl.path)
        assertEquals("appId=abcde&osVersion=36.0.0&appVersion=1.0.0&deviceId=deviceId", requestUrl.query)
    }

    private fun assertConfigResponseDeserialized(cfg: RemoteConfig?) {
        checkNotNull(cfg)
        assertEquals(remoteConfig.backgroundActivityConfig, cfg.backgroundActivityConfig)
    }

    private fun assertConfigResponseNotDeserialized(cfg: RemoteConfig?) {
        assertNull(cfg)
    }

    private fun assertErrorTracked(type: SdkErrorType) {
        assertEquals(type.toString(), errorHandler.sdkErrorMessages.single().msg)
    }

    private data class CallData(
        val request: RecordedRequest?,
        val deserializedConfig: RemoteConfig?,
    )

    private fun pollRequest(): RecordedRequest? = server.takeRequest(1, TimeUnit.SECONDS)

    private fun paddedConfig(decompressedBytes: Int): Buffer {
        val body = Buffer()
        GzipSink(body).buffer().use {
            val prefix = """{"threshold":1"""
            it.writeUtf8(prefix)
            it.writeUtf8(" ".repeat(decompressedBytes - prefix.length - 1))
            it.writeUtf8("""}""")
        }
        return body
    }

    private companion object {
        const val MAX_CONFIG_BYTES = 3 * 1024 * 1024
    }
}
