package io.embrace.android.embracesdk.internal.instrumentation

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeHttpsURLConnection
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.fakes.FakeURLStreamHandler
import io.embrace.android.embracesdk.fakes.FakeURLStreamHandlerFactory
import io.embrace.android.embracesdk.fakes.behavior.FakeNetworkBehavior
import io.embrace.android.embracesdk.instrumentation.huclite.DelegatingInstrumentedURLStreamHandlerFactory
import io.embrace.android.embracesdk.instrumentation.huclite.FAKE_TIME_MS
import io.embrace.android.embracesdk.instrumentation.huclite.InstrumentedHttpsURLConnection
import io.embrace.android.embracesdk.instrumentation.huclite.InstrumentedUrlStreamHandlerFactory
import io.embrace.android.embracesdk.instrumentation.huclite.testUrl
import io.embrace.android.embracesdk.internal.network.http.HttpRequestInfoModifierChain
import io.embrace.android.embracesdk.internal.network.logging.EmbraceDomainCountLimiter
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.opentelemetry.kotlin.semconv.HttpAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Field
import java.net.URL
import java.net.URLStreamHandlerFactory

class HucLiteDataSourceTest {
    private lateinit var factoryFieldRef: Field
    private lateinit var fakeTelemetryDestination: FakeTelemetryDestination
    private lateinit var fakeTelemetryService: FakeInternalTelemetryService
    private lateinit var fakeClock: FakeClock
    private lateinit var fakeErrorHandler: FakeErrorHandler
    private lateinit var domainCountLimiter: EmbraceDomainCountLimiter
    private lateinit var wrappedConnection: FakeHttpsURLConnection
    private lateinit var hucLiteDataSource: HucLiteDataSource
    private var staticFactorySetAttempts = 0

    @Before
    fun setup() {
        factoryField = null
        factoryFieldRef = checkNotNull(this::class.java.declaredFields.find { it.name == "factoryField" })
        factoryFieldRef.isAccessible = true
        staticFactorySetAttempts = 0
        domainCountLimiter = EmbraceDomainCountLimiter(
            defaultLimitSupplier = { 2 },
            domainLimitsSupplier = {
                mapOf(testUrl.host to 4)
            },
        )
        fakeTelemetryDestination = FakeTelemetryDestination()
        fakeTelemetryService = FakeInternalTelemetryService()
        fakeClock = FakeClock(FAKE_TIME_MS)
        fakeErrorHandler = FakeErrorHandler(throwOnSdkError = false)
        wrappedConnection = FakeHttpsURLConnection(testUrl)
        hucLiteDataSource = createHucLiteDataSource()
    }

    private fun createHucLiteDataSource(
        networkBehavior: FakeNetworkBehavior = FakeNetworkBehavior(domainCountLimiter = domainCountLimiter),
        configureModifiers: (HttpRequestInfoModifierChain) -> Unit = {},
    ): HucLiteDataSource = HucLiteDataSource(
        args = FakeInstrumentationArgs(
            configService = FakeConfigService(networkBehavior = networkBehavior),
            destination = fakeTelemetryDestination,
            errorHandler = fakeErrorHandler,
            clock = fakeClock,
            telemetryService = fakeTelemetryService,
        ).apply { configureModifiers(httpRequestInfoModifierChain) },
        streamHandlerFactoryFieldProvider = { factoryFieldRef },
        factoryInstaller = {
            factoryField = it
            attemptToSetURLStreamHandlerFactory(it)
        },
        httpsHandlerClassProvider = { FakeURLStreamHandler::class.java },
    )

    @Test
    fun `specific domain limit enforced`() {
        repeat(5) {
            hucLiteDataSource.createRequestData(
                wrappedConnection = wrappedConnection,
                clock = fakeClock,
            )?.apply {
                startRequest()
                completeRequest(200)
            }
        }
        assertEquals(4, fakeTelemetryDestination.createdSpans.size)
    }

    @Test
    fun `default limit enforced`() {
        wrappedConnection.urlProvider = { URL("https://fakeurl.burger/test/xyz?doStuff=true") }
        repeat(5) {
            hucLiteDataSource.createRequestData(
                wrappedConnection = wrappedConnection,
                clock = fakeClock,
            )?.apply {
                startRequest()
                completeRequest(200)
            }
        }
        assertEquals(2, fakeTelemetryDestination.createdSpans.size)
    }

    @Test
    fun `applied limit is tracked when domain limit is exceeded`() {
        // Make 5 requests - the last one should exceed the limit of 4 for testUrl.host
        repeat(5) {
            hucLiteDataSource.createRequestData(
                wrappedConnection = wrappedConnection,
                clock = fakeClock,
            )?.apply {
                startRequest()
                completeRequest(200)
            }
        }

        // 4 spans should be recorded, 1 should be dropped
        assertEquals(4, fakeTelemetryDestination.createdSpans.size)
        assertEquals("huc_network_request" to AppliedLimitType.Drop, fakeTelemetryService.appliedLimits.first())
    }

    @Test
    fun `a registered modifier alters the reported url and method`() {
        val ds = createHucLiteDataSource(
            configureModifiers = { chain ->
                chain.add {
                    it.url = "https://redacted.burger/api"
                    it.httpMethod = "POST"
                }
            },
        )

        ds.createRequestData(
            wrappedConnection = wrappedConnection,
            clock = fakeClock,
        )?.apply {
            startRequest()
            completeRequest(200)
        }

        with(fakeTelemetryDestination.createdSpans.single()) {
            assertEquals("https://redacted.burger/api", attributes["url.full"])
            assertEquals("POST", attributes[HttpAttributes.HTTP_REQUEST_METHOD])
            assertEquals("POST /api", name)
        }
    }

    @Test
    fun `a registered modifier alters the reported url and name of a request that errors`() {
        val ds = createHucLiteDataSource(
            configureModifiers = { chain ->
                chain.add { it.url = "https://redacted.burger/users/{id}?token=abc" }
            },
        )

        ds.createRequestData(
            wrappedConnection = wrappedConnection,
            clock = fakeClock,
        )?.apply {
            startRequest()
            clientError(IOException("Nope"))
        }

        with(fakeTelemetryDestination.createdSpans.single()) {
            assertEquals("https://redacted.burger/users/{id}", attributes["url.full"])
            assertEquals("GET /users/{id}", name)
        }
    }

    @Test
    fun `userinfo, query and fragment are stripped from a completed request`() {
        wrappedConnection.urlProvider = { URL(SECRET_URL) }
        hucLiteDataSource.createRequestData(
            wrappedConnection = wrappedConnection,
            clock = fakeClock,
        )?.apply {
            startRequest()
            completeRequest(200)
        }
        with(fakeTelemetryDestination.createdSpans.single()) {
            assertEquals("https://fakeurl.pizza/path", attributes["url.full"])
            assertEquals("GET /path", name)
        }
    }

    @Test
    fun `userinfo, query and fragment are stripped from a request that errors`() {
        wrappedConnection.urlProvider = { URL(SECRET_URL) }
        hucLiteDataSource.createRequestData(
            wrappedConnection = wrappedConnection,
            clock = fakeClock,
        )?.apply {
            startRequest()
            clientError(IOException("Nope"))
        }
        with(fakeTelemetryDestination.createdSpans.single()) {
            assertEquals("https://fakeurl.pizza/path", attributes["url.full"])
            assertEquals("GET /path", name)
        }
    }

    @Test
    fun `path override is kept and the query is stripped`() {
        wrappedConnection.urlProvider = { URL(SECRET_URL) }
        wrappedConnection.requestPropertyValues["x-emb-path"] = "/override/path"
        hucLiteDataSource.createRequestData(
            wrappedConnection = wrappedConnection,
            clock = fakeClock,
        )?.apply {
            startRequest()
            completeRequest(200)
        }
        with(fakeTelemetryDestination.createdSpans.single()) {
            assertEquals("https://fakeurl.pizza/override/path", attributes["url.full"])
            assertEquals("GET /override/path", name)
        }
    }

    @Test
    fun `a modifier cannot reintroduce a query string`() {
        val ds = createHucLiteDataSource(
            configureModifiers = { chain ->
                chain.add { it.url = "https://redacted.burger/api?token=abc" }
            },
        )
        ds.createRequestData(
            wrappedConnection = wrappedConnection,
            clock = fakeClock,
        )?.apply {
            startRequest()
            completeRequest(200)
        }
        assertEquals("https://redacted.burger/api", fakeTelemetryDestination.createdSpans.single().attributes["url.full"])
    }

    @Test
    fun `a modifier url that cannot be parsed names the span with no path`() {
        val ds = createHucLiteDataSource(
            configureModifiers = { chain ->
                chain.add { it.url = "redacted.burger/api" }
            },
        )
        ds.createRequestData(
            wrappedConnection = wrappedConnection,
            clock = fakeClock,
        )?.apply {
            startRequest()
            completeRequest(200)
        }
        assertEquals("GET ", fakeTelemetryDestination.createdSpans.single().name)
        assertTrue(fakeErrorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `record only if URL is enabled`() {
        val ds = createHucLiteDataSource(
            networkBehavior = FakeNetworkBehavior(
                urlEnabled = false,
                domainCountLimiter = domainCountLimiter,
            ),
        )

        ds.createRequestData(
            wrappedConnection = wrappedConnection,
            clock = fakeClock,
        )?.apply {
            startRequest()
            completeRequest(200)
        }
        assertEquals(0, fakeTelemetryDestination.createdSpans.size)
    }

    @Test
    fun `initialization with no previous factory works correctly`() {
        hucLiteDataSource.onDataCaptureEnabled()
        assertTrue(factoryField is InstrumentedUrlStreamHandlerFactory)
        assertEquals(1, staticFactorySetAttempts)
        attemptToSetURLStreamHandlerFactory(FakeURLStreamHandlerFactory())
        assertEquals(2, staticFactorySetAttempts)
    }

    @Test
    fun `initialization with existing factory works correctly`() {
        factoryField = FakeURLStreamHandlerFactory()
        hucLiteDataSource.onDataCaptureEnabled()
        assertTrue(factoryField is DelegatingInstrumentedURLStreamHandlerFactory)
    }

    @Test
    fun `initialization via data source only happens once`() {
        hucLiteDataSource.onDataCaptureEnabled()
        hucLiteDataSource.onDataCaptureEnabled()
        assertEquals(1, staticFactorySetAttempts)
    }

    @Test
    fun `connections are not instrumented after capture is disabled`() {
        hucLiteDataSource.onDataCaptureEnabled()
        val handler = checkNotNull(factoryField).createURLStreamHandler("https")
        assertTrue(URL(null, testUrl.toString(), handler).openConnection() is InstrumentedHttpsURLConnection)

        hucLiteDataSource.onDataCaptureDisabled()
        assertFalse(URL(null, testUrl.toString(), handler).openConnection() is InstrumentedHttpsURLConnection)

        hucLiteDataSource.onDataCaptureEnabled()
        assertTrue(URL(null, testUrl.toString(), handler).openConnection() is InstrumentedHttpsURLConnection)
        assertEquals(1, staticFactorySetAttempts)
    }

    @Test
    fun `delegating factory stops instrumenting after capture is disabled`() {
        factoryField = FakeURLStreamHandlerFactory()
        hucLiteDataSource.onDataCaptureEnabled()
        hucLiteDataSource.onDataCaptureDisabled()
        val handler = checkNotNull(factoryField).createURLStreamHandler("https")
        assertFalse(URL(null, testUrl.toString(), handler).openConnection() is InstrumentedHttpsURLConnection)
    }

    private fun attemptToSetURLStreamHandlerFactory(
        factory: URLStreamHandlerFactory,
    ) {
        try {
            URL.setURLStreamHandlerFactory(factory)
        } catch (t: Throwable) {
            if (t.message != "factory already defined") {
                throw t
            }
        } finally {
            staticFactorySetAttempts++
        }
    }

    companion object {
        private const val SECRET_URL = "https://u:p@fakeurl.pizza/path?token=abc#frag"

        var factoryField: URLStreamHandlerFactory? = null
    }
}
