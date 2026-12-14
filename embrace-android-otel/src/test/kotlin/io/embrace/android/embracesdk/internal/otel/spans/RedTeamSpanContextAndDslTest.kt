package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSessionIdsProvider
import io.embrace.android.embracesdk.fakes.FakeSpanService
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.otel.config.OtelSdkConfig
import io.embrace.android.embracesdk.internal.otel.export.immediateExportDispatcher
import io.embrace.android.embracesdk.internal.otel.logs.LogSinkImpl
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkWrapper
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.opentelemetry.kotlin.tracing.createInvalidSpanContext
import io.opentelemetry.kotlin.tracing.createSpanContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Red-team tests for the public SpanContext API (C7) and the span DSL (C8).
 * Belongs at embrace-android-otel/src/test/kotlin/io/embrace/android/embracesdk/internal/otel/spans/.
 * Setup is copied from SpanServiceImplTest.
 */
@RunWith(Parameterized::class)
internal class RedTeamSpanContextAndDslTest(
    private val otelSdkMode: OtelSdkMode,
) {
    private lateinit var spanRepository: SpanRepository
    private lateinit var dataValidator: DataValidator
    private lateinit var spansService: SpanServiceImpl
    private val clock = FakeClock()
    private val otelClock = FakeOtelKotlinClock(clock)

    @Before
    fun setup() {
        spanRepository = SpanRepository(FakeErrorHandler())
        dataValidator = DataValidator(telemetryService = FakeInternalTelemetryService())
        spansService = createSpanService()
    }

    // C7 case 2.5: the TracingApi KDoc says a remote parent can be extracted from a traceparent header or built with
    // createSpanContext(). A traceparent whose flags are 00, and createSpanContext() left at its defaults, are both unsampled.
    @Test
    fun `C7 2_5 unsampled remote parent still starts a recording span`() {
        val unsampled = createSpanContext(REMOTE_TRACE_ID, REMOTE_SPAN_ID) { isRemote = true }.toEmbraceSpanContext()
        assertFalse(unsampled.traceFlags.isSampled)

        val span = spansService.startSpan(name = "remote-child", parent = unsampled, internal = false)
        assertTrue("a span with an unsampled remote parent is dropped", span.isRecording)
        assertEquals(REMOTE_TRACE_ID, span.traceId)
        assertTrue(span.end())
        with(spanRepository.completedOtelSpans().single { it.name == "remote-child" }) {
            assertEquals(REMOTE_TRACE_ID, traceId)
            assertEquals(REMOTE_SPAN_ID, parentSpanId)
        }
    }

    @Test
    fun `C7 2_5 unsampled remote parent still records a completed span`() {
        val unsampled = createSpanContext(REMOTE_TRACE_ID, REMOTE_SPAN_ID) { isRemote = true }.toEmbraceSpanContext()
        assertTrue(
            spansService.recordCompletedSpan(name = "completed", startTimeMs = 10, endTimeMs = 20, parent = unsampled, internal = false),
        )
        assertEquals(REMOTE_SPAN_ID, spanRepository.completedOtelSpans().single { it.name == "completed" }.parentSpanId)
    }

    @Test
    fun `C7 2_5 unsampled local context from another tracer is usable as a parent`() {
        val unsampledLocal = createSpanContext(REMOTE_TRACE_ID, REMOTE_SPAN_ID).toEmbraceSpanContext()
        val span = spansService.startSpan(name = "child", parent = unsampledLocal, internal = false)
        assertTrue("a span with an unsampled untracked parent is dropped", span.isRecording)
    }

    // C7 case 2.10: a context names a span by trace ID and span ID together. TelemetryDestinationImpl.startSpanCapture checks
    // the trace ID before treating a span ID as tracked; SpanServiceImpl.resolveParent looks up by span ID alone.
    @Test
    fun `C7 2_10 tracked span id under another trace id is not resolved to the tracked span`() {
        val tracked = spansService.startSpan(name = "tracked", internal = false)
        val otherTrace = createSpanContext(REMOTE_TRACE_ID, tracked.spanId) {
            isRemote = true
            isSampled = true
        }.toEmbraceSpanContext()

        val child = spansService.startSpan(name = "child", parent = otherTrace, internal = false)
        assertTrue(child.isRecording)
        assertNull("resolved to a span of another trace", child.parent)
        assertEquals(REMOTE_TRACE_ID, child.traceId)
    }

    // C7 case 2.9
    @Test
    fun `C7 2_9 no-op span is refused as parent and as link`() {
        assertEquals(NoopEmbraceSdkSpan, spansService.startSpan(name = "child", parent = NoopEmbraceSdkSpan, internal = false))
        val span = spansService.startSpan(name = "linker", internal = false)
        assertFalse(span.addLink(NoopEmbraceSdkSpan))
        assertTrue(checkNotNull(span.snapshot()).links.isNullOrEmpty())
    }

    // C7 case 2.2: an unstarted EmbraceSpan is refused as a link because its context is invalid. An invalid context that is not
    // an EmbraceSpan, which is what the toEmbraceSpanContext() helpers return when they cannot adapt, should be refused too.
    @Test
    fun `C7 2_2 invalid span context is refused as a link`() {
        val span = spansService.startSpan(name = "linker", internal = false)
        assertFalse(span.addLink(createInvalidSpanContext().toEmbraceSpanContext()))
        assertFalse(span.addLink(invalidEmbraceSpanContext))
        assertTrue(checkNotNull(span.snapshot()).links.isNullOrEmpty())
    }

    // C7 cases 2.5 and 2.8: links
    @Test
    fun `C7 2_8 stopped span and unsampled remote context are accepted as links`() {
        val stopped = spansService.startSpan(name = "stopped", internal = false).apply { end() }
        val unsampled = createSpanContext(REMOTE_TRACE_ID, REMOTE_SPAN_ID) { isRemote = true }.toEmbraceSpanContext()
        val span = spansService.startSpan(name = "linker", internal = false)
        assertTrue(span.addLink(stopped))
        assertTrue(span.addLink(unsampled))
        val links = checkNotNull(checkNotNull(span.snapshot()).links)
        assertEquals(setOf(stopped.spanId, REMOTE_SPAN_ID), links.map { it.spanId }.toSet())
    }

    // C7 case 2.11: the parent ended in an earlier session part and is no longer tracked.
    @Test
    fun `C7 2_11 child of a parent that is no longer tracked is still auto terminated`() {
        val parent = spansService.startSpan(name = "parent", internal = false, autoTerminationMode = AutoTerminationMode.OnBackground)
        assertTrue(parent.end())
        spanRepository.clearCompletedEmbraceSpans()

        val child = spansService.startSpan(
            name = "child",
            parent = parent,
            internal = false,
            autoTerminationMode = AutoTerminationMode.OnBackground,
        )
        assertTrue(child.isRecording)
        spanRepository.autoTerminateEmbraceSpans(clock.now())
        assertFalse("OnBackground child of an untracked parent is left recording", child.isRecording)
    }

    // C8 case 3.S1: SpanStartDsl.setAttribute KDoc: "replacing any existing value for [key]".
    @Test
    fun `C8 3_S1 setAttribute replaces an existing key at the attribute limit`() {
        val span = spansService.startSpan(name = "span", internal = false)
        val max = dataValidator.otelLimitsConfig.getMaxCustomAttributeCount()
        repeat(max) { assertTrue(span.setAttribute("key$it", "value")) }
        assertFalse(span.setAttribute("one-too-many", "value"))

        assertTrue("an existing key cannot be updated once the span holds $max attributes", span.setAttribute("key0", "updated"))
        assertEquals("updated", span.attributes()["key0"])
    }

    @Test
    fun `C8 3_S1 blank key is rejected and an empty list is kept`() {
        val span = spansService.startSpan(name = "span", internal = false)
        assertFalse(span.setAttribute(" ", "value"))
        assertTrue(span.setAttribute("empty", emptyList<String>()))
        assertTrue(span.end())
        val completed = spanRepository.completedOtelSpans().single { it.name == "span" }
        assertEquals("[]", completed.attributes?.findAttributeValue("empty"))
    }

    // C8 case 3.S7: an exception event without the exception is of no use, so the exception's own attributes must survive the
    // event attribute limit whatever the caller passes.
    @Test
    fun `C8 3_S7 recordException keeps the exception attributes when caller attributes reach the event attribute limit`() {
        val span = spansService.startSpan(name = "span", internal = false)
        val callerAttributes = (0 until dataValidator.otelLimitsConfig.getMaxEventAttributeCount()).associate { "key$it" to "value" }
        assertTrue(span.recordException(IllegalStateException("boom"), callerAttributes))

        val event = checkNotNull(checkNotNull(span.snapshot()).events).single()
        val attributes = checkNotNull(event.attributes)
        assertEquals("java.lang.IllegalStateException", attributes.findAttributeValue("exception.type"))
        assertEquals("boom", attributes.findAttributeValue("exception.message"))
        assertNotNull(attributes.findAttributeValue("exception.stacktrace"))
    }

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
            externalExportDispatcher = immediateExportDispatcher(),
        )
        val otelSdkWrapper = OtelSdkWrapper(
            otelClock = otelClock,
            configuration = otelSdkConfig,
            spanServiceProvider = ::FakeSpanService,
            errorHandler = FakeErrorHandler(),
            useKotlinSdk = otelSdkMode.useKotlinSdk,
        )
        val embraceSpanFactory = EmbraceSpanFactoryImpl(
            openTelemetryClock = otelClock,
            spanRepository = spanRepository,
            dataValidator = dataValidator,
            telemetryService = FakeInternalTelemetryService(),
            errorHandler = FakeErrorHandler(),
        )
        return SpanServiceImpl(
            spanRepository = spanRepository,
            dataValidator = dataValidator,
            canStartNewSpan = { _: Boolean, _: EmbType -> true },
            embraceSpanFactory = embraceSpanFactory,
            tracer = otelSdkWrapper.sdkTracer,
            openTelemetry = otelSdkWrapper.openTelemetryKotlin,
        )
    }

    companion object {
        private const val REMOTE_TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
        private const val REMOTE_SPAN_ID = "b7ad6b7169203331"

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
