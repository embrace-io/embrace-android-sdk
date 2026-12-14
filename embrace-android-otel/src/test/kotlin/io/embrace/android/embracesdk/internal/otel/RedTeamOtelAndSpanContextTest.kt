// Target path: embrace-android-otel/src/test/kotlin/io/embrace/android/embracesdk/internal/otel/RedTeamOtelAndSpanContextTest.kt
// Run command: ./gradlew :embrace-android-otel:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.otel.RedTeamOtelAndSpanContextTest"
package io.embrace.android.embracesdk.internal.otel

import io.embrace.android.embracesdk.context.SpanContext
import io.embrace.android.embracesdk.context.TraceFlags
import io.embrace.android.embracesdk.context.TraceState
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
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.otel.config.OtelSdkConfig
import io.embrace.android.embracesdk.internal.otel.export.immediateExportDispatcher
import io.embrace.android.embracesdk.internal.otel.logs.LogSinkImpl
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkFactory
import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkWrapper
import io.embrace.android.embracesdk.internal.otel.sdk.loadOtelSdkFactories
import io.embrace.android.embracesdk.internal.otel.sdk.toAttributeValue
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanFactoryImpl
import io.embrace.android.embracesdk.internal.otel.spans.NoopEmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.otel.spans.SpanServiceImpl
import io.embrace.android.embracesdk.internal.otel.spans.invalidEmbraceSpanContext
import io.embrace.android.embracesdk.internal.otel.spans.toEmbraceSpanContext
import io.embrace.android.embracesdk.internal.otel.spans.toOtelSpanContext
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.context.createContextKey
import io.opentelemetry.kotlin.context.currentContext
import io.opentelemetry.kotlin.context.rootContext
import io.opentelemetry.kotlin.tracing.createInvalidSpanContext
import io.opentelemetry.kotlin.tracing.createSpanContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(Parameterized::class)
internal class RedTeamOtelAndSpanContextTest(
    private val otelSdkMode: OtelSdkMode,
) {

    companion object {
        private const val REMOTE_TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
        private const val OTHER_TRACE_ID = "11111111111111111111111111111111"
        private const val REMOTE_SPAN_ID = "00f067aa0ba902b7"

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }

    private lateinit var clock: FakeClock
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var spanRepository: SpanRepository
    private lateinit var spanExporter: FakeSpanExporter
    private lateinit var otelSdkConfig: OtelSdkConfig
    private lateinit var otelSdkWrapper: OtelSdkWrapper
    private lateinit var spanService: SpanServiceImpl
    private var canStartNewSpanCalls = 0

    @Before
    fun setUp() {
        clock = FakeClock()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        telemetryService = FakeInternalTelemetryService()
        spanRepository = SpanRepository(errorHandler)
        spanExporter = FakeSpanExporter()
        otelSdkConfig = OtelSdkConfig(
            spanRepository = spanRepository,
            logSink = LogSinkImpl(errorHandler),
            sdkName = "sdk",
            sdkVersion = "1.0",
            appVersion = "1.0.0",
            packageName = "com.example.app",
            systemInfo = SystemInfo(),
            uuidSource = TestUuidSource(),
            externalExportDispatcher = immediateExportDispatcher(),
        ).apply {
            externalConfig.addSpanExporter(spanExporter)
            externalConfig.addLogExporter(FakeLogRecordExporter())
        }
        val otelClock = FakeOtelKotlinClock(clock)
        val dataValidator = DataValidator(telemetryService = telemetryService)
        val factory = EmbraceSpanFactoryImpl(
            openTelemetryClock = otelClock,
            spanRepository = spanRepository,
            dataValidator = dataValidator,
            telemetryService = telemetryService,
            errorHandler = errorHandler,
        )
        lateinit var serviceRef: SpanServiceImpl
        otelSdkWrapper = OtelSdkWrapper(
            otelClock = otelClock,
            configuration = otelSdkConfig,
            spanServiceProvider = { serviceRef },
            errorHandler = errorHandler,
            useKotlinSdk = otelSdkMode.useKotlinSdk,
        )
        serviceRef = SpanServiceImpl(
            spanRepository = spanRepository,
            dataValidator = dataValidator,
            canStartNewSpan = { _, _ ->
                canStartNewSpanCalls++
                true
            },
            embraceSpanFactory = factory,
            tracer = otelSdkWrapper.sdkTracer,
            openTelemetry = otelSdkWrapper.openTelemetryKotlin,
        )
        spanService = serviceRef
    }

    // Finding 1 / C7 case 2.5: unsampled remote SpanContext & default createSpanContext() are dropped
    @Test
    fun `C7_2_5 unsampled remote span context and default createSpanContext should parent new spans`() {
        val defaultCreated = createSpanContext(REMOTE_TRACE_ID, REMOTE_SPAN_ID).toEmbraceSpanContext()
        assertTrue(defaultCreated.isValid)
        assertFalse(defaultCreated.traceFlags.isSampled)

        val childFromDefault = spanService.startSpan(name = "child-default", parent = defaultCreated)
        assertTrue("Expected span started with default createSpanContext() parent to record", childFromDefault.isRecording)
        assertEquals(REMOTE_TRACE_ID, childFromDefault.traceId)
        assertEquals(REMOTE_SPAN_ID, childFromDefault.snapshot()?.parentSpanId)
        assertTrue(childFromDefault.end())

        val unsampledRemote = createSpanContext(REMOTE_TRACE_ID, REMOTE_SPAN_ID) {
            isRemote = true
            isSampled = false
        }.toEmbraceSpanContext()
        assertTrue(
            "Expected recordCompletedSpan with unsampled remote parent to succeed",
            spanService.recordCompletedSpan(name = "completed-remote", startTimeMs = 10, endTimeMs = 20, parent = unsampledRemote),
        )
    }

    // Finding 2 / C6 case 1.18: EmbTracer ignores implicit currentContext() attached by OTel Kotlin
    @Test
    fun `C6_1_18 EmbTracer startSpan without explicit parentContext should inherit implicit currentContext`() {
        val tracer = otelSdkWrapper.openTelemetryKotlin.tracerProvider.getTracer("app-tracer")
        val parent = tracer.startSpan("parent")
        val scope = currentContext().storeSpan(parent).attach()
        val child = try {
            tracer.startSpan("child")
        } finally {
            scope.detach()
        }
        child.end()
        parent.end()

        val exportedChild = spanExporter.exportedSpans.single { it.name == "child" }
        assertEquals(parent.spanContext.traceId, exportedChild.spanContext.traceId)
        assertEquals(parent.spanContext.spanId, exportedChild.parent.spanId)
    }

    // Finding 5 / C8 case 3.S2: cyclic AnyValue overflows stack in toAttributeValue()
    @Test
    fun `C8_3_S2 cyclic AnyValue does not overflow stack in toAttributeValue or setAttribute`() {
        val list = mutableListOf<AnyValue>(AnyValue.StringValue("a"))
        val cyclicList = AnyValue.ListValue(list)
        list.add(cyclicList)

        val retained = cyclicList.toAttributeValue()
        assertTrue(retained is String || retained is AnyValue)

        val map = mutableMapOf<String, AnyValue>()
        val cyclicMap = AnyValue.MapValue(map)
        map["self"] = cyclicMap
        val retainedMap = cyclicMap.toAttributeValue()
        assertTrue(retainedMap is String || retainedMap is AnyValue)
    }

    // Finding 6a / C6 & C8: throwing or mutable custom resource attribute in ExternalOtelConfig
    @Test
    fun `C6_1_21 throwing custom resource attribute should not break OtelSdkWrapper initialization and mutable value should be copied`() {
        val cfg = OtelSdkConfig(
            spanRepository = SpanRepository(errorHandler),
            logSink = LogSinkImpl(errorHandler),
            sdkName = "sdk",
            sdkVersion = "1.0",
            appVersion = "1.0.0",
            packageName = "com.example.app",
            systemInfo = SystemInfo(),
            uuidSource = TestUuidSource(),
            externalExportDispatcher = immediateExportDispatcher(),
        )
        val exporter = FakeSpanExporter()
        val bytes = byteArrayOf(1, 2, 3)
        cfg.externalConfig.addSpanExporter(exporter)
        cfg.externalConfig.setResourceAttribute("bytes", bytes)
        cfg.externalConfig.setResourceAttribute(
            "bad",
            object {
                override fun toString(): String = error("boom")
            },
        )
        bytes[0] = 99

        val wrapper = OtelSdkWrapper(
            otelClock = FakeOtelKotlinClock(clock),
            configuration = cfg,
            spanServiceProvider = ::FakeSpanService,
            errorHandler = errorHandler,
            useKotlinSdk = otelSdkMode.useKotlinSdk,
        )
        wrapper.sdkTracer.startSpan("test").end()
        val exportedBytes = exporter.exportedSpans.single().resource.attributes["bytes"] as? ByteArray
        assertArrayEquals(byteArrayOf(1, 2, 3), exportedBytes)
    }

    // Finding 6b / C8 case 3.S2: one throwing attribute in addEvent/addLink/recordCompletedSpan should not drop the whole item
    @Test
    fun `C8_3_S2 throwing attribute in addEvent addLink or recordCompletedSpan drops only that attribute`() {
        val throwing = object {
            override fun toString(): String = error("always throws")
        }
        val span = spanService.startSpan(name = "s", internal = false)
        val linked = spanService.startSpan(name = "linked", internal = false)

        assertTrue(span.addEvent("ev", null, mapOf("ok" to "v", "bad" to throwing)))
        assertTrue(span.addLink(linked, mapOf("ok" to "v", "bad" to throwing)))
        assertTrue(span.end())
        assertTrue(linked.end())

        val exported = spanExporter.exportedSpans.single { it.name == "s" }
        assertEquals(1, exported.events.size)
        assertEquals("v", exported.events.single().attributes["ok"])
        assertEquals(1, exported.links.size)
        assertEquals("v", exported.links.single().attributes["ok"])

        assertTrue(
            spanService.recordCompletedSpan(
                name = "completed",
                startTimeMs = 10,
                endTimeMs = 20,
                internal = false,
                attributes = mapOf("ok" to "v", "bad" to throwing),
            ),
        )
        val completed = spanExporter.exportedSpans.single { it.name == "completed" }
        assertEquals("v", completed.attributes["ok"])
    }

    // Finding 7 / C7 cases 2.2, 2.8, 2.9: invalid non-EmbraceSpan SpanContext rejected by addLink
    @Test
    fun `C7_2_2 addLink rejects invalid non-EmbraceSpan SpanContext`() {
        val span = spanService.startSpan(name = "s", internal = false)
        val unstarted = spanService.createSpan(name = "unstarted", internal = false)

        assertFalse(span.addLink(invalidEmbraceSpanContext))
        assertFalse(span.addLink(unstarted.spanContext))
        assertFalse(span.addLink(NoopEmbraceSdkSpan.spanContext))
        assertFalse(span.addLink(createInvalidSpanContext().toEmbraceSpanContext()))
        assertTrue(span.links().isEmpty())
        assertTrue(span.end())
    }

    // Finding 8 / C7 case 2.10: tracked spanId under a different traceId must not hijack remote parent
    @Test
    fun `C7_2_10 remote parent sharing spanId with tracked span under different traceId keeps its own traceId`() {
        val tracked = spanService.startSpan(name = "tracked", internal = false)
        val remoteSameSpanId = createSpanContext(OTHER_TRACE_ID, tracked.spanId) {
            isRemote = true
            isSampled = true
        }.toEmbraceSpanContext()
        assertNotEquals(tracked.traceId, remoteSameSpanId.traceId)

        val child = spanService.startSpan(name = "child", parent = remoteSameSpanId, internal = false)
        assertTrue(child.isRecording)
        assertEquals(OTHER_TRACE_ID, child.traceId)
        assertNull(child.parent)
        assertEquals(tracked.spanId, child.snapshot()?.parentSpanId)
    }

    // Finding 9 / C8 case 3.S1: setAttribute replaces existing key even at max custom attribute count
    @Test
    fun `C8_3_S1 setAttribute replaces existing key when at custom attribute count limit`() {
        val span = spanService.startSpan(name = "full", internal = false)
        repeat(100) { i ->
            assertTrue(span.setAttribute("k$i", "v$i"))
        }
        assertFalse(span.setAttribute("k100", "overflow"))
        assertTrue("Replacing an existing key at the limit must succeed", span.setAttribute("k0", "updated"))
        assertEquals("updated", span.attributes()["k0"])
    }

    // Finding 13 / C8: recordCompletedSpan rejects blank span names like createSpan/startSpan
    @Test
    fun `C8_3_S1 recordCompletedSpan rejects blank span names`() {
        assertFalse(spanService.recordCompletedSpan(name = "", startTimeMs = 10, endTimeMs = 20, internal = false))
        assertFalse(spanService.recordCompletedSpan(name = "   ", startTimeMs = 10, endTimeMs = 20, internal = false))
    }

    // Finding 15 / C8 case 3.S20: DataValidator.truncateAttribute respects bypassValidation in OTel-only mode
    @Test
    fun `C8_3_S20 truncateAttribute bypasses limits when bypassValidation is true`() {
        val validator = DataValidator(
            bypassValidation = { true },
            telemetryService = telemetryService,
        )
        val longKey = "k".repeat(200)
        val longValue = "v".repeat(2000)
        val (k, v) = validator.truncateAttribute(longKey, longValue, internal = false)
        assertEquals(longKey, k)
        assertEquals(longValue, v)
    }

    // Finding 17 / C6 case 1.19: ThreadLocalCurrentContextStorage out-of-order and cross-thread detach
    @Test
    fun `C6_1_19 kotlin-only context storage does not corrupt context on out-of-order or cross-thread detach`() {
        val factories = loadOtelSdkFactories(FakeErrorHandler())
        val kotlinFactory = factories.single(OtelSdkFactory::isKotlinSdk)
        val storage = checkNotNull(selectContextStorage(kotlinFactory, listOf(kotlinFactory)))
        val key = createContextKey<String>("k")

        val outer = storage.attach(rootContext().set(key, "A"))
        val inner = storage.attach(rootContext().set(key, "B"))
        // Out-of-order detach should not leave A leaked after both scopes are detached
        outer.detach()
        inner.detach()
        assertNull("Out-of-order detach leaked context A", storage.current().get(key))
    }

    // Finding 18 / C7 case 2.11: OnBackground child whose parent completed in an earlier session part
    @Test
    fun `C7_2_11 OnBackground child whose stopped parent was cleared still auto-terminates on background`() {
        val parent = spanService.startSpan(name = "parent", internal = false)
        assertTrue(parent.end())
        spanRepository.clearCompletedEmbraceSpans()

        val child = spanService.startSpan(
            name = "child",
            parent = parent,
            internal = false,
            autoTerminationMode = AutoTerminationMode.OnBackground,
        )
        assertTrue(child.isRecording)
        spanRepository.autoTerminateEmbraceSpans(clock.now())
        assertFalse("Child with AutoTerminationMode.OnBackground should terminate even after parent cleared", child.isRecording)
    }

    // C6 case 1.12: single-module fallback updates wrapper.useKotlinSdk accurately
    @Test
    fun `C6_1_12 wrapper useKotlinSdk reflects actual fallback factory when preferred factory is absent`() {
        val factories = loadOtelSdkFactories(FakeErrorHandler())
        val single = listOf(factories.single { it.isKotlinSdk != otelSdkMode.useKotlinSdk })
        val wrapper = OtelSdkWrapper(
            otelClock = FakeOtelKotlinClock(clock),
            configuration = otelSdkConfig,
            spanServiceProvider = ::FakeSpanService,
            errorHandler = errorHandler,
            useKotlinSdk = otelSdkMode.useKotlinSdk,
            sdkFactories = single,
        )
        assertEquals(!otelSdkMode.useKotlinSdk, wrapper.useKotlinSdk)
    }

    // C6 case 1.14 & 1.23: concurrent lazy initialization and span recording across threads
    @Test
    fun `C6_1_14_and_1_23 concurrent tracer and logger init and span recording succeed`() {
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        val failures = mutableListOf<Throwable>()
        repeat(4) { idx ->
            pool.execute {
                try {
                    start.await(2, TimeUnit.SECONDS)
                    if (idx % 2 == 0) {
                        val s = otelSdkWrapper.sdkTracer.startSpan("t-$idx")
                        s.end()
                    } else {
                        otelSdkWrapper.sdkLogger.emit(body = "log-$idx")
                    }
                } catch (t: Throwable) {
                    synchronized(failures) { failures.add(t) }
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        pool.shutdown()
        assertTrue("Unexpected concurrency failures: $failures", failures.isEmpty())
    }

    // C6 case 1.22: throwing customer SpanProcessor does not prevent Embrace export
    @Test
    fun `C6_1_22 throwing customer span processor does not block Embrace span export`() {
        val cfg = OtelSdkConfig(
            spanRepository = SpanRepository(errorHandler),
            logSink = LogSinkImpl(errorHandler),
            sdkName = "sdk",
            sdkVersion = "1.0",
            appVersion = "1.0.0",
            packageName = "com.example.app",
            systemInfo = SystemInfo(),
            uuidSource = TestUuidSource(),
            externalExportDispatcher = immediateExportDispatcher(),
        )
        val exporter = FakeSpanExporter()
        cfg.externalConfig.addSpanExporter(exporter)
        cfg.externalConfig.addSpanProcessor(
            FakeSpanProcessor(
                onStartAction = { error("processor onStart boom") },
                onEndAction = { error("processor onEnd boom") },
            ),
        )
        val wrapper = OtelSdkWrapper(
            otelClock = FakeOtelKotlinClock(clock),
            configuration = cfg,
            spanServiceProvider = ::FakeSpanService,
            errorHandler = errorHandler,
            useKotlinSdk = otelSdkMode.useKotlinSdk,
        )
        wrapper.sdkTracer.startSpan("survives").end()
        assertEquals(1, exporter.exportedSpans.size)
    }

    // C7 case 2.6: malformed caller-implemented SpanContext with wrong-length byte arrays
    @Test
    fun `C7_2_6 malformed caller-implemented SpanContext converts safely to invalid OTel context`() {
        val malformed = object : SpanContext {
            override val traceId: String = "short"
            override val traceIdBytes: ByteArray = byteArrayOf(1, 2)
            override val spanId: String = "short"
            override val spanIdBytes: ByteArray = byteArrayOf(3)
            override val traceFlags: TraceFlags = invalidEmbraceSpanContext.traceFlags
            override val isValid: Boolean = true
            override val isRemote: Boolean = true
            override val traceState: TraceState = invalidEmbraceSpanContext.traceState
        }
        val otel = malformed.toOtelSpanContext()
        assertFalse(otel.isValid)
    }
}
