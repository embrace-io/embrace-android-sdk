package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSessionIdsProvider
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.config.OtelSdkConfig
import io.embrace.android.embracesdk.internal.otel.export.ExternalExportDispatcher
import io.embrace.android.embracesdk.internal.otel.logs.LogSinkImpl
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkWrapper
import io.embrace.android.embracesdk.internal.payload.Span
import io.opentelemetry.kotlin.context.currentContext
import io.opentelemetry.kotlin.tracing.createSpanContext
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Red-team reproductions for the 10.0 span API and the OTel layer. Each test states the expected behavior and fails
 * at 618d0b782. Belongs at
 * embrace-android-otel/src/test/kotlin/io/embrace/android/embracesdk/internal/otel/spans/RedTeamApiOtelTest.kt
 */
@RunWith(Parameterized::class)
internal class RedTeamApiOtelTest(private val useKotlinSdk: Boolean) {

    private val clock = FakeClock()
    private val otelClock = FakeOtelKotlinClock(clock)
    private val spanRepository = SpanRepository(FakeErrorHandler(throwOnSdkError = false))
    private val dataValidator = DataValidator(telemetryService = FakeInternalTelemetryService())
    private lateinit var wrapper: OtelSdkWrapper
    private val externalConfig = ExternalOtelConfig()
    private val service: SpanServiceImpl by lazy { createSpanService() }

    @Test
    fun `F28 span with an unsampled remote parent is recorded`() {
        // what the TracingApi KDoc tells apps to build: createSpanContext() defaults to isSampled = false
        val remote = createSpanContext(REMOTE_TRACE_ID, REMOTE_SPAN_ID) { isRemote = true }.toEmbraceSpanContext()
        val span = service.startSpan(name = "child", parent = remote, internal = false)
        assertTrue("span was dropped", span.isValid)
        assertEquals(REMOTE_TRACE_ID, span.traceId)
        assertTrue(service.recordCompletedSpan(name = "completed", startTimeMs = 10, endTimeMs = 20, parent = remote, internal = false))
    }

    @Test
    fun `F29 a parent context in another trace joins that trace even when its span id matches a tracked span`() {
        val tracked = service.startSpan(name = "tracked", internal = false)
        val foreign = createSpanContext(REMOTE_TRACE_ID, tracked.spanId) { isRemote = true; isSampled = true }.toEmbraceSpanContext()
        val child = service.startSpan(name = "child", parent = foreign, internal = false)
        assertTrue("span was dropped", child.isValid)
        assertEquals("the child joined the tracked span's trace", REMOTE_TRACE_ID, child.traceId)
    }

    @Test
    fun `F52 otel tracer span with no explicit parent inherits the span the app attached to the current context`() {
        val tracer = service.let { wrapper.openTelemetryKotlin.tracerProvider.getTracer("app") }
        val parent = tracer.startSpan("parent")
        val scope = currentContext().storeSpan(parent).attach()
        val child = try {
            tracer.startSpan("child")
        } finally {
            scope.detach()
        }
        child.end()
        parent.end()
        assertEquals(parent.spanContext.traceId, child.spanContext.traceId)
        assertEquals(parent.spanContext.spanId, completed("child").parentSpanId)
    }

    @Test
    fun `F40 attribute value limit holds for a value mutated after it is set`() {
        val list = mutableListOf("a")
        val span = service.startSpan(name = "mutable", internal = false)
        assertTrue(span.setAttribute("list", list))
        repeat(20_000) { list.add("element-$it") }
        span.end()
        val length = checkNotNull(completed("mutable").attributes?.single { it.key == "list" }?.data).length
        assertTrue("attribute value is $length chars", length <= 1024)
    }

    @Test
    fun `F39 span starts when a configure attribute's toString throws`() {
        val flaky = object {
            var calls = 0
            override fun toString(): String = if (++calls == 2) error("boom") else "ok"
        }
        val span = service.startSpan(name = "configured", internal = false, startAction = { setAttribute("k", flaky) })
        assertTrue("span was dropped", span.isValid)
    }

    @Test
    fun `F58 recordException keeps the exception attributes when custom attributes fill the event`() {
        val span = service.startSpan(name = "exc", internal = false)
        assertTrue(span.recordException(IllegalStateException("boom"), (1..10).associate { "k$it" to "v" }))
        span.end()
        val keys = checkNotNull(completed("exc").events).single().attributes.orEmpty().map { it.key }
        assertTrue("event attributes are $keys", keys.contains("exception.type"))
    }

    @Test
    fun `F59 setAttribute replaces an existing key when the span is at the attribute limit`() {
        val span = service.startSpan(name = "limit", internal = false)
        repeat(100) { assertTrue(span.setAttribute("key$it", "v")) }
        assertTrue(span.setAttribute("key0", "new"))
    }

    @Test
    fun `F41 array attribute is recorded by content`() {
        val span = service.startSpan(name = "array", internal = false)
        span.setAttribute("tags", arrayOf("a", "b"))
        span.end()
        assertEquals("[a, b]", completed("array").attributes?.single { it.key == "tags" }?.data)
    }


    @Test
    fun `F38 a resource attribute whose toString throws does not turn off span recording`() {
        val hostile = object {
            override fun toString(): String = error("hostile toString")
        }
        externalConfig.setResourceAttribute("app.info", hostile)
        val span = service.startSpan(name = "after-hostile-resource", internal = false)
        assertTrue("span was dropped; tracer is ${wrapper.sdkTracer::class.java.simpleName}", span.isValid)
    }

    @Test
    fun `F60 spans from the otel tracer show creation attributes and links to onStart`() {
        val seen = mutableListOf<Map<String, Any>>()
        externalConfig.addSpanProcessor(FakeSpanProcessor(onStartAction = { seen.add(it.attributes) }))
        val tracer = service.let { wrapper.openTelemetryKotlin.tracerProvider.getTracer("app") }
        tracer.startSpan("with-attrs") { setStringAttribute("k", "v") }.end()
        assertTrue("onStart saw $seen", seen.any { it["k"] == "v" })
    }

    @Test
    fun `F60 span parent reflects the parent context passed to the otel tracer`() {
        val seen = mutableMapOf<String, String>()
        externalConfig.addSpanProcessor(FakeSpanProcessor(onEndAction = { seen[it.name] = it.parent.spanId }))
        val tracer = service.let { wrapper.openTelemetryKotlin.tracerProvider.getTracer("app") }
        val parent = tracer.startSpan("parent")
        val child = tracer.startSpan("child", currentContext().storeSpan(parent))
        child.end()
        parent.end()
        assertEquals(parent.spanContext.spanId, seen["child"])
    }

    @Test
    fun `F60 span parent seen by onStart reflects the parent context passed to the otel tracer`() {
        val seen = mutableMapOf<String, String>()
        externalConfig.addSpanProcessor(FakeSpanProcessor(onStartAction = { seen[it.name] = it.parent.spanId }))
        val tracer = service.let { wrapper.openTelemetryKotlin.tracerProvider.getTracer("app") }
        val parent = tracer.startSpan("parent")
        val child = tracer.startSpan("child", currentContext().storeSpan(parent))
        child.end()
        parent.end()
        assertEquals(parent.spanContext.spanId, seen["child"])
    }

    @Test
    fun `F53 recordCompletedSpan rejects a blank name`() {
        assertFalse(service.recordCompletedSpan(name = "", startTimeMs = 10, endTimeMs = 20, internal = false))
    }

    @Test
    fun `F53 control startSpan rejects a blank name`() {
        assertFalse(service.startSpan(name = "", internal = false).isValid)
    }

    private fun completed(name: String): Span = spanRepository.completedOtelSpans().single { it.name == name }

    private fun createSpanService(): SpanServiceImpl {
        val otelSdkConfig = OtelSdkConfig(
            spanRepository = spanRepository,
            logSink = LogSinkImpl(FakeErrorHandler()),
            sdkName = "test-sdk",
            sdkVersion = "1.0",
            appVersion = "1.0.0",
            packageName = "com.test.app",
            systemInfo = SystemInfo(),
            uuidSource = TestUuidSource(),
            sessionIdsProvider = { FakeSessionIdsProvider(userSessionId = "fake-session-id") },
            processIdentifierProvider = { "fake-pid" },
            externalExportDispatcher = ExternalExportDispatcher(FakeErrorHandler()) { Dispatchers.Unconfined },
            externalConfig = externalConfig,
        )
        wrapper = OtelSdkWrapper(
            otelClock = otelClock,
            configuration = otelSdkConfig,
            spanServiceProvider = { service },
            errorHandler = FakeErrorHandler(throwOnSdkError = false),
            useKotlinSdk = useKotlinSdk,
        )
        val embraceSpanFactory = EmbraceSpanFactoryImpl(
            openTelemetryClock = otelClock,
            spanRepository = spanRepository,
            dataValidator = dataValidator,
            redactionFunction = { _, value -> value },
            telemetryService = FakeInternalTelemetryService(),
            errorHandler = FakeErrorHandler(throwOnSdkError = false),
        )
        return SpanServiceImpl(
            spanRepository = spanRepository,
            dataValidator = dataValidator,
            canStartNewSpan = { _: Boolean, _: EmbType -> true },
            embraceSpanFactory = embraceSpanFactory,
            tracer = wrapper.sdkTracer,
            openTelemetry = wrapper.openTelemetryKotlin,
        )
    }

    companion object {
        private const val REMOTE_TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
        private const val REMOTE_SPAN_ID = "b7ad6b7169203331"

        @JvmStatic
        @Parameterized.Parameters(name = "useKotlinSdk={0}")
        fun params(): List<Boolean> = listOf(true, false)
    }
}
