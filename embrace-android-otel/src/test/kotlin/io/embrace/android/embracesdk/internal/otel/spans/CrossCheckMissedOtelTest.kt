package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.internal.config.instrumented.OtelLimitsConfigImpl
import io.embrace.android.embracesdk.internal.otel.createSdkOtelInstance
import io.embrace.android.embracesdk.internal.otel.impl.EmbOpenTelemetry
import io.embrace.android.embracesdk.internal.otel.impl.EmbTracerProvider
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.loadOtelSdkFactories
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.getTracer
import io.opentelemetry.kotlin.toOtelJavaApi
import io.opentelemetry.kotlin.tracing.Span
import io.opentelemetry.kotlin.tracing.SpanContext
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
internal class CrossCheckMissedOtelTest(
    private val otelSdkMode: OtelSdkMode,
) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }

    private val clock = FakeClock(1000L)
    private val startedAttrs = mutableMapOf<String, Map<String, Any>>()
    private val startedLinkCounts = mutableMapOf<String, Int>()
    private val endedSpans = mutableListOf<ReadableSpan>()
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private var canStartCalls = 0
    private lateinit var rawOtel: OpenTelemetry
    private lateinit var embOtel: OpenTelemetry
    private lateinit var spanRepository: SpanRepository
    private lateinit var spanService: SpanServiceImpl

    @Before
    fun setup() {
        val otelClock = FakeOtelKotlinClock(clock)
        rawOtel = createSdkOtelInstance(
            clock = otelClock,
            useKotlinSdk = otelSdkMode.useKotlinSdk,
            sdkFactories = loadOtelSdkFactories(FakeErrorHandler()),
            tracerProvider = {
                export {
                    FakeSpanProcessor(
                        onStartAction = { span: ReadWriteSpan ->
                            startedAttrs[span.name] = span.attributes.toMap()
                            startedLinkCounts[span.name] = span.links.size
                        },
                        onEndAction = { endedSpans.add(it) },
                    )
                }
            },
        )
        spanRepository = SpanRepository(FakeErrorHandler())
        spanService = SpanServiceImpl(
            spanRepository = spanRepository,
            dataValidator = DataValidator(telemetryService = FakeInternalTelemetryService()),
            canStartNewSpan = { _, _ ->
                canStartCalls++
                true
            },
            embraceSpanFactory = EmbraceSpanFactoryImpl(
                openTelemetryClock = otelClock,
                spanRepository = spanRepository,
                dataValidator = DataValidator(telemetryService = FakeInternalTelemetryService()),
                telemetryService = FakeInternalTelemetryService(),
                errorHandler = errorHandler,
            ),
            tracer = rawOtel.getTracer("test"),
            openTelemetry = rawOtel,
        )
        embOtel = EmbOpenTelemetry(rawOtel) {
            EmbTracerProvider(rawOtel, { spanService }, otelClock, errorHandler)
        }
    }

    @Test
    fun `implicit current OTel context is inherited by Embrace OTel tracer`() {
        val tracer = embOtel.tracerProvider.getTracer("my.lib")
        val parent = tracer.startSpan("parent")
        val scope = Span.storeInContext(Context.current(), parent).attach()
        try {
            tracer.startSpan("child").end()
        } finally {
            scope.detach()
            parent.end()
        }
        val expParent = endedSpans.single { it.name == "parent" }
        val expChild = endedSpans.single { it.name == "child" }
        assertEquals(
            "child traceId=${expChild.spanContext.traceId} parentSpanId=${expChild.parent.spanId}",
            expParent.spanContext.spanId,
            expChild.parent.spanId,
        )
    }

    @Test
    fun `startSpan creation action attributes and links reach SpanProcessor onStart`() {
        val remoteCtx = SpanContext.create("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7") {
            isSampled = true
            isRemote = true
        }
        val tracer = embOtel.tracerProvider.getTracer("my.lib")
        tracer.startSpan("kotlin-action") {
            setStringAttribute("k", "v")
            addLink(remoteCtx)
        }.end()

        val javaTracer = embOtel.toOtelJavaApi().getTracer("java.lib")
        javaTracer.spanBuilder("java-builder").setAttribute("k", "v").startSpan().end()

        assertEquals(
            "kotlinAttr=${startedAttrs["kotlin-action"]?.get("k")} kotlinLinks=${startedLinkCounts["kotlin-action"]} javaAttr=${startedAttrs["java-builder"]?.get("k")}",
            Triple("v", 1, "v"),
            Triple(
                startedAttrs["kotlin-action"]?.get("k"),
                startedLinkCounts["kotlin-action"],
                startedAttrs["java-builder"]?.get("k"),
            ),
        )
    }

    @Test
    fun `EmbSpan parent reflects explicit OTel parentContext`() {
        val remoteCtx = SpanContext.create("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7") {
            isSampled = true
            isRemote = true
        }
        val tracer = embOtel.tracerProvider.getTracer("my.lib")
        val child = tracer.startSpan(
            "child",
            parentContext = Span.storeInContext(Context.root(), Span.nonRecording(remoteCtx)),
        )
        val liveParent = child.parent
        child.end()
        assertEquals("live parent.spanId=${liveParent.spanId}", remoteCtx.spanId, liveParent.spanId)
    }

    @Test
    fun `recordCompletedSpan rejects blank span names without consuming budget`() {
        val before = canStartCalls
        val result = spanService.recordCompletedSpan("", 100L, 200L, internal = false)
        assertFalse("blank name was accepted", result)
        assertEquals("blank name consumed a span budget slot", before, canStartCalls)
        assertTrue("blank-named span was exported", endedSpans.none { it.name.isBlank() })
    }

    @Test
    fun `setAttribute replaces an existing key when span is at maxCustomAttributeCount`() {
        val span = spanService.startSpan(name = "full-attrs", internal = false)
        val max = OtelLimitsConfigImpl.getMaxCustomAttributeCount()
        repeat(max) { i -> assertTrue(span.setAttribute("k$i", "old-$i")) }
        val updated = span.setAttribute("k0", "new-0")
        span.end()
        val exported = endedSpans.single { it.name == "full-attrs" }
        assertTrue("setAttribute rejected replacing existing key at cap", updated)
        assertEquals("new-0", exported.attributes["k0"])
    }
}
