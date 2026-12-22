package io.embrace.android.embracesdk.internal.otel.sdk

import io.embrace.android.embracesdk.assertions.assertExpectedAttributes
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.fakes.FakeSpanService
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.otel.config.OtelSdkConfig
import io.embrace.android.embracesdk.internal.otel.createSdkOtelInstance
import io.embrace.android.embracesdk.internal.otel.export.immediateExportDispatcher
import io.embrace.android.embracesdk.internal.otel.logs.LogSink
import io.embrace.android.embracesdk.internal.otel.logs.LogSinkImpl
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.ContextKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(Parameterized::class)
internal class OpenTelemetrySdkTest(
    private val otelSdkMode: OtelSdkMode,
) {

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }

    private lateinit var spanRepository: SpanRepository
    private lateinit var logSink: LogSink
    private lateinit var systemInfo: SystemInfo
    private lateinit var configuration: OtelSdkConfig
    private lateinit var spanExporter: FakeSpanExporter
    private lateinit var logExporter: FakeLogRecordExporter
    private lateinit var sdk: OtelSdkWrapper

    @Before
    fun setup() {
        spanRepository = SpanRepository(FakeErrorHandler())
        logSink = LogSinkImpl(FakeErrorHandler())
        systemInfo = SystemInfo()
        sdk = createSdkWrapper()
    }

    @Test
    fun `check resource added by sdk tracer`() {
        sdk.sdkTracer.startSpan("test").end()
        spanExporter.exportedSpans.single().resource.assertExpectedAttributes(
            expectedServiceName = configuration.packageName,
            expectedServiceVersion = configuration.appVersion,
            systemInfo = systemInfo,
            expectedDistroName = configuration.sdkName,
            expectedDistroVersion = configuration.sdkVersion,
        )
    }

    @Test
    fun `check resource added by sdk logger`() {
        sdk.sdkLogger.emit()
        checkNotNull(logExporter.exportedLogs).single().resource.assertExpectedAttributes(
            expectedServiceName = configuration.packageName,
            expectedServiceVersion = configuration.appVersion,
            systemInfo = systemInfo,
            expectedDistroName = configuration.sdkName,
            expectedDistroVersion = configuration.sdkVersion,
        )
    }

    @Test
    fun `sdk name and version used as instrumentation scope for tracer instance used by embrace`() {
        sdk.sdkTracer
            .startSpan("test")
            .end()
        with(spanExporter.exportedSpans.single().instrumentationScopeInfo) {
            assertEquals(configuration.sdkName, name)
            assertEquals(configuration.sdkVersion, version)
            assertNull(schemaUrl)
        }
    }

    @Test
    fun `instrumentation scope set properly on external tracer`() {
        val tracer = sdk.openTelemetryKotlin.tracerProvider.getTracer(
            name = "testScope",
            version = "v1",
            schemaUrl = "url",
        )
        tracer.startSpan("test").end()
        with(spanExporter.exportedSpans.single().instrumentationScopeInfo) {
            assertEquals("testScope", name)
            assertEquals("v1", version)
            assertEquals("url", schemaUrl)
        }
    }

    @Test
    fun `sdk name and version used as instrumentation scope for logger instance used by embrace`() {
        sdk.sdkLogger.emit()
        with(logExporter.exportedLogs.single().instrumentationScopeInfo) {
            assertEquals(configuration.sdkName, name)
            assertEquals(configuration.sdkVersion, version)
            assertNull(schemaUrl)
        }
    }

    @Test
    fun `instrumentation scope set properly on external logger`() {
        val loggerProvider = sdk.openTelemetryKotlin.loggerProvider
        val logger = loggerProvider.getLogger(
            name = "testScope",
            version = "v1",
            schemaUrl = "url",
        )
        logger.emit()
        with(logExporter.exportedLogs.single().instrumentationScopeInfo) {
            assertEquals("testScope", name)
            assertEquals("v1", version)
            assertEquals("url", schemaUrl)
        }
    }

    @Test
    fun `verify that the default StorageContext is used`() {
        System.clearProperty("io.opentelemetry.context.contextStorageProvider")
        sdk = createSdkWrapper()
        assertEquals("default", System.getProperty("io.opentelemetry.context.contextStorageProvider"))
    }

    @Test
    fun `sdk factory selection`() {
        val factories = loadOtelSdkFactories(FakeErrorHandler())
        assertEquals(setOf(true, false), factories.map(OtelSdkFactory::isKotlinSdk).toSet())
        assertEquals(otelSdkMode.useKotlinSdk, sdk.useKotlinSdk)

        val available = factories.filter { it.isKotlinSdk != otelSdkMode.useKotlinSdk }
        assertEquals(!otelSdkMode.useKotlinSdk, selectOtelSdkFactory(available, otelSdkMode.useKotlinSdk).isKotlinSdk)
        assertThrows(IllegalStateException::class.java) { selectOtelSdkFactory(emptyList(), otelSdkMode.useKotlinSdk) }
    }

    @Test
    fun `wrapper reports the fallback sdk when the preferred factory is absent`() {
        val fallback = loadOtelSdkFactories(FakeErrorHandler()).filter { it.isKotlinSdk != otelSdkMode.useKotlinSdk }
        val wrapper = createSdkWrapper(sdkFactories = fallback)
        assertEquals(!otelSdkMode.useKotlinSdk, wrapper.useKotlinSdk)
    }

    @Test
    fun `concurrent tracer and logger init and span recording succeed`() {
        val threadCount = 4
        val pool = Executors.newFixedThreadPool(threadCount)
        val start = CountDownLatch(1)
        val failures = ConcurrentLinkedQueue<Throwable>()
        try {
            val futures = (0 until threadCount).map { idx ->
                pool.submit {
                    start.await()
                    runCatching {
                        if (idx % 2 == 0) {
                            sdk.sdkTracer.startSpan("span-$idx").end()
                        } else {
                            sdk.sdkLogger.emit(body = "log-$idx")
                        }
                    }.onFailure(failures::add)
                }
            }
            start.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            pool.shutdown()
        }
        assertTrue("unexpected failures: $failures", failures.isEmpty())
        assertEquals(setOf("span-0", "span-2"), spanExporter.exportedSpans.map { it.name }.toSet())
        assertEquals(threadCount / 2, logExporter.exportedLogs.size)
    }

    @Test
    fun `throwing customer span processor does not block span export`() {
        sdk = createSdkWrapper { config ->
            config.externalConfig.addSpanProcessor(
                FakeSpanProcessor(
                    onStartAction = { error("onStart boom") },
                    onEndAction = { error("onEnd boom") },
                ),
            )
        }
        sdk.sdkTracer.startSpan("survives").end()
        assertEquals("survives", spanExporter.exportedSpans.single().name)
    }

    @Test
    fun `implicit context is confined to the thread that attached it`() {
        // creating the SDK installs its context storage
        createSdkOtelInstance(
            useKotlinSdk = otelSdkMode.useKotlinSdk,
            sdkFactories = loadOtelSdkFactories(FakeErrorHandler()),
            clock = FakeOtelKotlinClock(FakeClock()),
        )
        val key = ContextKey.create<String>("test-key")
        val root = Context.root()
        val attached = root.set(key, "value")

        val scope = attached.attach()
        try {
            assertEquals("value", Context.current().get(key))

            val executor = Executors.newSingleThreadExecutor()
            try {
                val otherThreadValue = executor.submit<String?> { Context.current().get(key) }
                assertNull(otherThreadValue.get(1, TimeUnit.SECONDS))
            } finally {
                executor.shutdown()
            }
        } finally {
            scope.detach()
        }

        assertNull(Context.current().get(key))
    }

    private fun createOtelSdkConfig(): OtelSdkConfig {
        val configuration = OtelSdkConfig(
            spanRepository = spanRepository,
            logSink = logSink,
            sdkName = "sdk",
            sdkVersion = "1.0",
            appVersion = "2.5.1",
            packageName = "com.test.app",
            systemInfo = systemInfo,
            uuidSource = TestUuidSource(),
            errorHandler = FakeErrorHandler(),
            externalExportDispatcher = immediateExportDispatcher(),
            telemetryService = FakeInternalTelemetryService(),
            bypassLimits = { false },
        )
        spanExporter = FakeSpanExporter()
        logExporter = FakeLogRecordExporter()
        configuration.externalConfig.addSpanExporter(spanExporter)
        configuration.externalConfig.addLogExporter(logExporter)

        return configuration
    }

    private fun createSdkWrapper(
        sdkFactories: List<OtelSdkFactory> = loadOtelSdkFactories(FakeErrorHandler()),
        configure: (OtelSdkConfig) -> Unit = {},
    ): OtelSdkWrapper {
        configuration = createOtelSdkConfig().apply(configure)
        return OtelSdkWrapper(
            otelClock = FakeOtelKotlinClock(FakeClock()),
            configuration = configuration,
            spanServiceProvider = ::FakeSpanService,
            errorHandler = FakeErrorHandler(),
            useKotlinSdk = otelSdkMode.useKotlinSdk,
            sdkFactories = sdkFactories,
        )
    }
}
