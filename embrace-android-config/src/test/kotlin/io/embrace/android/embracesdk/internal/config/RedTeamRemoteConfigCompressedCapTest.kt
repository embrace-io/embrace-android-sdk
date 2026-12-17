package io.embrace.android.embracesdk.internal.config

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.config.FakeBaseUrlConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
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

internal class RedTeamRemoteConfigCompressedCapTest {

    private lateinit var server: MockWebServer
    private lateinit var source: OkHttpRemoteConfigSource
    private lateinit var errorHandler: FakeErrorHandler

    @Before
    fun setUp() {
        server = MockWebServer().apply {
            protocols = listOf(Protocol.HTTP_1_1)
            start()
        }
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val baseUrl = server.url("api").toString()
        source = OkHttpRemoteConfigSource(
            lazyOf(OkHttpClient.Builder().build()),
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

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `a gzip response with an oversized FNAME header exceeding 3 MiB is rejected`() {
        val standardGzip = Buffer()
        GzipSink(standardGzip).buffer().use { it.writeUtf8("{}") }
        val raw = standardGzip.readByteArray()

        // Valid gzip header with FNAME flag (0x08) and a 4 MiB filename before the NUL terminator,
        // followed by the compressed "{}" body (2 bytes decompressed).
        val oversizedHeader = Buffer().apply {
            write(byteArrayOf(0x1f, 0x8b.toByte(), 0x08, 0x08, 0, 0, 0, 0, 0, 0))
            val chunk = ByteArray(8192) { 'A'.code.toByte() }
            repeat(512) { write(chunk) } // 4 MiB (> 3 MiB cap)
            writeByte(0)
            write(raw, 10, raw.size - 10)
        }

        server.enqueue(MockResponse().setResponseCode(200).setBody(oversizedHeader))
        assertNull(source.getConfig())
    }
}
