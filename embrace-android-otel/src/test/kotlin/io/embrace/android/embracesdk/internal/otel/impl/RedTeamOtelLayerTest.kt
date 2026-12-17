package io.embrace.android.embracesdk.internal.otel.impl

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.internal.otel.createSdkOtelInstance
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.loadOtelSdkFactories
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanFactoryImpl
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.otel.spans.SpanServiceImpl
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.getTracer
import io.opentelemetry.kotlin.tracing.Span
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
internal class RedTeamOtelLayerTest(
    private val otelSdkMode: OtelSdkMode,
) {

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }

    private val clock = FakeClock()
    private val otelClock = FakeOtelKotlinClock(clock)
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private val startedCreatedSpans = mutableListOf<Span>()
    private val endedSpans = mutableListOf<ReadableSpan>()
    private var allowNewSpans = true

    private lateinit var sdkOtel: OpenTelemetry
    private lateinit var spanService: SpanServiceImpl
    private lateinit var embOpenTelemetry: EmbOpenTelemetry

    @Before
    fun setup() {
        startedCreatedSpans.clear()
        endedSpans.clear()
        allowNewSpans = true
        sdkOtel = createSdkOtelInstance(
            clock = otelClock,
            useKotlinSdk = otelSdkMode.useKotlinSdk,
            sdkFactories = loadOtelSdkFactories(FakeErrorHandler()),
            tracerProvider = {
                export {
                    FakeSpanProcessor(
                        onStartAction = { startedCreatedSpans.add(it.createdSpan) },
                        onEndAction = { endedSpans.add(it) },
                    )
                }
            },
        )
        val spanRepository = SpanRepository(errorHandler)
        val dataValidator = DataValidator(telemetryService = FakeInternalTelemetryService())
        spanService = SpanServiceImpl(
            spanRepository = spanRepository,
            dataValidator = dataValidator,
            canStartNewSpan = { _, _ -> allowNewSpans },
            embraceSpanFactory = EmbraceSpanFactoryImpl(
                openTelemetryClock = otelClock,
                spanRepository = spanRepository,
                dataValidator = dataValidator,
                telemetryService = FakeInternalTelemetryService(),
                errorHandler = errorHandler,
            ),
            tracer = sdkOtel.getTracer("sdk"),
            openTelemetry = sdkOtel,
        )
        embOpenTelemetry = EmbOpenTelemetry(
            impl = sdkOtel,
            traceProviderSupplier = {
                EmbTracerProvider(sdkOtel, { spanService }, otelClock, errorHandler)
            },
        )
    }

    @Test
    fun `blank span name through EmbTracer preserves parent span context`() {
        val tracer = embOpenTelemetry.tracerProvider.getTracer("app")
        val parent = tracer.startSpan("parent")
        val parentCtx = Span.storeInContext(Context.root(), parent)

        val dropped = tracer.startSpan("", parentContext = parentCtx)

        assertFalse(dropped.isRecording())
        assertEquals(parent.spanContext.traceId, dropped.spanContext.traceId)
        assertEquals(parent.spanContext.spanId, dropped.spanContext.spanId)
        parent.end()
    }

    @Test
    fun `span dropped by session limit through EmbTracer preserves parent span context`() {
        val tracer = embOpenTelemetry.tracerProvider.getTracer("app")
        val parent = tracer.startSpan("parent")
        val parentCtx = Span.storeInContext(Context.root(), parent)

        allowNewSpans = false
        val dropped = tracer.startSpan("over-limit", parentContext = parentCtx)

        assertFalse(dropped.isRecording())
        assertEquals(parent.spanContext.traceId, dropped.spanContext.traceId)
        assertEquals(parent.spanContext.spanId, dropped.spanContext.spanId)
        parent.end()
    }

    @Test
    fun `EmbTracerProvider forwards instrumentation scope attributes`() {
        val tracer = embOpenTelemetry.tracerProvider.getTracer(
            name = "my-lib",
            version = "1.2.3",
            attributes = { setStringAttribute("scope.key", "scope-value") },
        )
        tracer.startSpan("op").end()

        val exported = endedSpans.single()
        assertEquals("scope-value", exported.instrumentationScopeInfo.attributes["scope.key"])
    }

    @Test
    fun `ReadWriteSpan createdSpan equals the span returned by EmbTracer`() {
        val tracer = embOpenTelemetry.tracerProvider.getTracer("app")
        val returned = tracer.startSpan("op")
        returned.end()

        val seenInProcessor = startedCreatedSpans.single()
        assertTrue(seenInProcessor == returned && returned == seenInProcessor)
    }
}
