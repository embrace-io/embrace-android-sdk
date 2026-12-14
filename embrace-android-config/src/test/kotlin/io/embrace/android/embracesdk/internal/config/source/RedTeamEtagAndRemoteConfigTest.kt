package io.embrace.android.embracesdk.internal.config.source

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeRemoteConfigStore
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.config.FakeBaseUrlConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.store.StoredConfigResponse
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class RedTeamEtagAndRemoteConfigTest {

    private lateinit var server: MockWebServer
    private lateinit var source: OkHttpRemoteConfigSource
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var validBody: Buffer

    @Before
    fun setUp() {
        server = MockWebServer().apply {
            protocols = listOf(Protocol.HTTP_1_1)
            start()
        }
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        validBody = gzipJson(RemoteConfig(threshold = 50))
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

    // C14 Case 14 & 15: exact 256-char, weak, quoted, tab
    @Test
    fun `isValidEtag accepts 256-char, weak, and quoted etags and rejects tab and 257-char`() {
        assertTrue(isValidEtag("a".repeat(256)))
        assertFalse(isValidEtag("a".repeat(257)))
        assertTrue(isValidEtag("""W/"abc123""""))
        assertTrue(isValidEtag(""""abc123""""))
        assertFalse(isValidEtag("a\tb"))
    }

    // FINDING (C14 Case 15): isValidEtag accepts empty and whitespace-only ETags
    @Test
    fun `finding - isValidEtag should reject empty and whitespace-only etags`() {
        assertFalse("Empty ETag should not be valid", isValidEtag(""))
        assertFalse("Whitespace-only ETag should not be valid", isValidEtag("   "))
    }

    // C14 Case 16: two ETag headers uses the last header per OkHttp semantics
    @Test
    fun `two ETag headers replays the last valid header`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(validBody.copy())
                .addHeader("etag", "first")
                .addHeader("etag", "second"),
        )
        assertNotNull(source.getConfig())
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(304))
        source.getConfig()
        assertEquals("second", server.takeRequest().getHeader("If-None-Match"))
    }

    // C14 Case 17 (part 2): 304 with an invalid ETag clears the stored ETag
    @Test
    fun `304 with invalid ETag clears stored ETag`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody(validBody.copy()).setHeader("etag", "v1"))
        assertNotNull(source.getConfig())
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(304).addHeaderLenient("etag", "café"))
        assertNull(source.getConfig())
        assertEquals("v1", server.takeRequest().getHeader("If-None-Match"))

        server.enqueue(MockResponse().setResponseCode(200).setBody(validBody.copy()))
        assertNotNull(source.getConfig())
        assertNull(server.takeRequest().getHeader("If-None-Match"))
    }

    // FINDING: 200 response with valid ETag whose body fails to parse/decompress/exceeds cap poisons this.etag
    @Test
    fun `finding - failed 200 body read must not persist the response ETag`() {
        val malformedGzip = Buffer()
        GzipSink(malformedGzip).buffer().use { it.writeUtf8("{not valid json") }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("etag", "v2")
                .setBody(malformedGzip),
        )
        assertNull(source.getConfig())
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(200).setBody(validBody.copy()).setHeader("etag", "v2"))
        source.getConfig()
        val retryRequest = server.takeRequest()
        assertNull(
            "ETag from failed 200 response must not be sent on retry",
            retryRequest.getHeader("If-None-Match"),
        )
    }

    // FINDING: 200 response over MAX_CONFIG_SIZE_BYTES poisons this.etag
    @Test
    fun `finding - oversized 200 response must not persist its ETag`() {
        val oversized = Buffer()
        GzipSink(oversized).buffer().use {
            it.writeUtf8("""{"threshold":1""")
            it.writeUtf8(" ".repeat(4 * 1024 * 1024))
            it.writeUtf8("}")
        }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("etag", "v-oversized")
                .setBody(oversized),
        )
        assertNull(source.getConfig())
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(200).setBody(validBody.copy()))
        source.getConfig()
        assertNull(
            "ETag from oversized 200 response must not be sent on retry",
            server.takeRequest().getHeader("If-None-Match"),
        )
    }

    // FINDING (C14 Case 17): 200 with no ETag after a valid ETag keeps stale ETag in memory and response
    @Test
    fun `finding - 200 response without ETag must clear previous ETag`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("etag", "v1")
                .setBody(validBody.copy()),
        )
        assertEquals("v1", source.getConfig()?.etag)
        server.takeRequest()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(gzipJson(RemoteConfig(threshold = 99))),
        )
        val second = checkNotNull(source.getConfig())
        server.takeRequest()
        assertNull("200 without ETag should not return stale ETag", second.etag)

        server.enqueue(MockResponse().setResponseCode(200).setBody(validBody.copy()))
        source.getConfig()
        assertNull("Subsequent request should not send stale ETag", server.takeRequest().getHeader("If-None-Match"))
    }

    // FINDING: CombinedRemoteConfigSource overwrites updated ETag back to startup ETag on every poll
    @Test
    fun `finding - CombinedRemoteConfigSource must not overwrite updated ETag with startup ETag on later polls`() {
        val executor = BlockingScheduledExecutorService(blockingMode = true)
        val store = FakeRemoteConfigStore()
        val combined = CombinedRemoteConfigSource(
            store = store,
            response = StoredConfigResponse(RemoteConfig(threshold = 10), "v1", null),
            httpSource = source,
            worker = BackgroundWorker(executor),
            errorHandler = errorHandler,
            intervalMs = 1000L,
        )

        server.enqueue(MockResponse().setResponseCode(200).setHeader("etag", "v2").setBody(validBody.copy()))
        server.enqueue(MockResponse().setResponseCode(304).setHeader("etag", "v2"))

        combined.scheduleConfigRequests()
        executor.runCurrentlyBlocked()
        assertEquals("v1", server.takeRequest().getHeader("If-None-Match"))

        // Advance to next scheduled poll
        executor.moveForwardAndRunBlocked(1000L)
        assertEquals(
            "Second poll should send updated ETag v2, not stale startup ETag v1",
            "v2",
            server.takeRequest().getHeader("If-None-Match"),
        )
    }

    private fun gzipJson(cfg: RemoteConfig): Buffer {
        val buf = Buffer()
        GzipSink(buf).buffer().use { sink ->
            TestPlatformSerializer().toJson(cfg, RemoteConfig.serializer(), sink.outputStream())
        }
        return buf
    }
}
