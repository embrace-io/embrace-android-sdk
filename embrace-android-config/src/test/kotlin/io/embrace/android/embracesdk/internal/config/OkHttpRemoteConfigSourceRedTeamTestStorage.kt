package io.embrace.android.embracesdk.internal.config

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.config.FakeBaseUrlConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.source.ConfigEndpoint
import io.embrace.android.embracesdk.internal.config.source.OkHttpRemoteConfigSource
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Belongs at:
 * embrace-android-config/src/test/kotlin/io/embrace/android/embracesdk/internal/config/OkHttpRemoteConfigSourceRedTeamTestStorage.kt
 *
 * Run with:
 * ./gradlew :embrace-android-config:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.config.OkHttpRemoteConfigSourceRedTeamTestStorage"
 */
internal class OkHttpRemoteConfigSourceRedTeamTestStorage {

    private lateinit var server: MockWebServer
    private lateinit var source: OkHttpRemoteConfigSource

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
            FakeErrorHandler(throwOnSdkError = false),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /**
     * Finding 6 (A6 / #4994): processResponse() stores the response ETag before decoding and bounding the body.
     * When a 200 response with ETag "v2" is rejected by BoundedInputStream (>3 MiB) or fails JSON parsing,
     * the next request sends If-None-Match: "v2", wedging future fetches on 304 Not Modified.
     */
    @Test
    fun `an oversized or corrupt 200 config response must not update the stored ETag`() {
        val oversized = Buffer()
        GzipSink(oversized).buffer().use { sink ->
            sink.writeUtf8("{\"padding\":\"")
            val chunk = "a".repeat(64 * 1024)
            repeat(50) { sink.writeUtf8(chunk) } // > 3 MiB uncompressed
            sink.writeUtf8("\"}")
        }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("ETag", "\"v2-oversized\"")
                .setBody(oversized),
        )
        assertNull(source.getConfig())

        val valid = Buffer()
        GzipSink(valid).buffer().use { sink ->
            TestPlatformSerializer().toJson(RemoteConfig(threshold = 50), RemoteConfig.serializer(), sink.outputStream())
        }
        server.enqueue(MockResponse().setResponseCode(200).addHeader("ETag", "\"v2-oversized\"").setBody(valid))

        source.getConfig()
        server.takeRequest()
        val secondRequest = server.takeRequest()
        assertNull(
            "Second fetch must not send If-None-Match for a response whose body failed to decode",
            secondRequest.getHeader("If-None-Match"),
        )
    }
}
