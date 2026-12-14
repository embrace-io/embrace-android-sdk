package io.embrace.android.embracesdk.internal.config

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.config.FakeBaseUrlConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.source.ConfigEndpoint
import io.embrace.android.embracesdk.internal.config.source.OkHttpRemoteConfigSource
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Red-team cases for the remote config source's ETag handling and bounded read that OkHttpRemoteConfigSourceTest
 * does not cover. Belongs beside it.
 *
 * Run: ./gradlew :embrace-android-config:test --tests "*OkHttpRemoteConfigSourceRedTeamTest"
 */
class OkHttpRemoteConfigSourceRedTeamTest {

    private lateinit var server: MockWebServer
    private lateinit var source: OkHttpRemoteConfigSource
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private val remoteConfig = RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(100f))

    @Before
    fun setUp() {
        server = MockWebServer().apply {
            protocols = listOf(Protocol.HTTP_1_1, Protocol.HTTP_2)
            start()
        }
        source = OkHttpRemoteConfigSource(
            lazyOf(OkHttpClient.Builder().build()),
            TestPlatformSerializer(),
            lazyOf(
                ConfigEndpoint(
                    "deviceId",
                    "1.0.0",
                    FakeInstrumentedConfig(baseUrls = FakeBaseUrlConfig(configImpl = server.url("api").toString())),
                    "1.0.0",
                    36,
                ),
            ),
            errorHandler,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun configBody(): Buffer {
        val buffer = Buffer()
        val sink = GzipSink(buffer).buffer()
        TestPlatformSerializer().toJson(remoteConfig, RemoteConfig.serializer(), sink.outputStream())
        return buffer
    }

    private fun paddedBody(decompressedBytes: Int): Buffer {
        val body = Buffer()
        GzipSink(body).buffer().use {
            val prefix = """{"threshold":1"""
            it.writeUtf8(prefix)
            it.writeUtf8(" ".repeat(decompressedBytes - prefix.length - 1))
            it.writeUtf8("""}""")
        }
        return body
    }

    private fun fetch(response: MockResponse): Pair<RemoteConfig?, RecordedRequest?> {
        server.enqueue(response)
        val cfg = source.getConfig()?.cfg
        return Pair(cfg, server.takeRequest(1, TimeUnit.SECONDS))
    }

    @Test
    fun `C14 case 10 - a config of exactly 3 MiB decompressed parses and one byte more does not`() {
        val (atLimit, _) = fetch(MockResponse().setResponseCode(200).setBody(paddedBody(3 * 1024 * 1024)))
        assertEquals(1, atLimit?.threshold)

        val (overLimit, _) = fetch(MockResponse().setResponseCode(200).setBody(paddedBody(3 * 1024 * 1024 + 1)))
        assertNull(overLimit)
    }

    @Test
    fun `C14 case 16 - with two ETag headers the last one is replayed, without surrounding spaces`() {
        fetch(
            MockResponse().setResponseCode(200).setBody(configBody())
                .addHeader("etag", "first")
                .addHeaderLenient("etag", "  second  "),
        )
        val (_, request) = fetch(MockResponse().setResponseCode(304))
        assertEquals("second", request?.getHeader("If-None-Match"))
    }

    @Test
    fun `C14 case 17 - a 200 with no ETag keeps the earlier ETag`() {
        fetch(MockResponse().setResponseCode(200).setBody(configBody()).setHeader("etag", "one"))
        val (cfg, _) = fetch(MockResponse().setResponseCode(200).setBody(configBody()))
        assertNotNull(cfg)
        val (_, request) = fetch(MockResponse().setResponseCode(304))
        // documents what the code does: the config of the second response is now paired with the first one's ETag
        assertEquals("one", request?.getHeader("If-None-Match"))
    }

    @Test
    fun `C14 case 17 - a 304 with an invalid ETag clears the stored one`() {
        fetch(MockResponse().setResponseCode(200).setBody(configBody()).setHeader("etag", "one"))
        fetch(MockResponse().setResponseCode(304).addHeaderLenient("etag", "café"))
        val (_, request) = fetch(MockResponse().setResponseCode(200).setBody(configBody()))
        assertNull(request?.getHeader("If-None-Match"))
    }

    /**
     * Finding: the ETag is taken from the response headers before the body is read (OkHttpRemoteConfigSource.kt:94-96),
     * so a response whose body then fails to read or parse leaves its ETag in place. The next fetch sends it, the
     * server answers 304, and the config that was never read is treated as already held.
     */
    @Test
    fun `finding - the ETag of a response whose body could not be read is not replayed`() {
        val (cfg, _) = fetch(
            MockResponse().setResponseCode(200).setBody(paddedBody(4 * 1024 * 1024)).setHeader("etag", "too-big"),
        )
        assertNull(cfg)
        val (_, request) = fetch(MockResponse().setResponseCode(304))
        assertNull(request?.getHeader("If-None-Match")) // fails: "too-big" is sent
    }

    @Test
    fun `finding - the ETag of a response with malformed json is not replayed`() {
        val body = Buffer()
        GzipSink(body).buffer().use { it.writeUtf8("""{"threshold":""") }
        val (cfg, _) = fetch(MockResponse().setResponseCode(200).setBody(body).setHeader("etag", "broken"))
        assertNull(cfg)
        val (_, request) = fetch(MockResponse().setResponseCode(304))
        assertNull(request?.getHeader("If-None-Match")) // fails: "broken" is sent
    }
}
