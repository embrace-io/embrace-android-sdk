package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.internal.otel.createSdkOtelInstance
import io.embrace.android.embracesdk.internal.otel.impl.EmbTracer
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.loadOtelSdkFactories
import io.embrace.android.embracesdk.spans.SpanStartDsl
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.attributes.AttributeContainer
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.getTracer
import io.opentelemetry.kotlin.tracing.SpanKind
import io.opentelemetry.kotlin.tracing.data.SpanLinkData
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import io.opentelemetry.kotlin.tracing.model.SpanLink
import io.opentelemetry.kotlin.tracing.sampling.Sampler
import io.opentelemetry.kotlin.tracing.sampling.SamplingResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
internal class SpanStartDslTest(
    private val otelSdkMode: OtelSdkMode,
) {

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }

    private val clock = FakeClock()
    private val sampledAttributes = mutableListOf<Map<String, Any>>()
    private val sampledLinks = mutableListOf<List<SpanLinkData>>()
    private val attributesOnStart = mutableListOf<Map<String, Any>>()
    private val linksOnStart = mutableListOf<List<SpanLinkData>>()
    private val endedSpans = mutableListOf<ReadableSpan>()
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private lateinit var openTelemetry: OpenTelemetry
    private lateinit var spanService: SpanServiceImpl

    @Before
    fun setup() {
        val otelClock = FakeOtelKotlinClock(clock)
        openTelemetry = createSdkOtelInstance(
            clock = otelClock,
            useKotlinSdk = otelSdkMode.useKotlinSdk,
            sdkFactories = loadOtelSdkFactories(FakeErrorHandler()),
            tracerProvider = {
                sampler { CapturingSampler(alwaysOn()) }
                export {
                    FakeSpanProcessor(
                        onStartAction = {
                            attributesOnStart.add(it.attributes.toMap())
                            linksOnStart.add(it.links.toList())
                        },
                        onEndAction = { endedSpans.add(it) },
                    )
                }
            },
        )
        val spanRepository = SpanRepository(FakeErrorHandler())
        spanService = SpanServiceImpl(
            spanRepository = spanRepository,
            dataValidator = DataValidator(telemetryService = FakeInternalTelemetryService()),
            canStartNewSpan = { _, _ -> true },
            embraceSpanFactory = EmbraceSpanFactoryImpl(
                openTelemetryClock = otelClock,
                spanRepository = spanRepository,
                dataValidator = DataValidator(telemetryService = FakeInternalTelemetryService()),
                redactionFunction = { key, value -> if (key == "password") "****" else value },
                telemetryService = FakeInternalTelemetryService(),
                errorHandler = errorHandler,
            ),
            tracer = openTelemetry.getTracer("test"),
            openTelemetry = openTelemetry,
        )
    }

    @Test
    fun `sampler sees attributes and links added by the start action`() {
        val linked = spanService.startSpan(name = "linked", internal = false)
        val span = spanService.startSpan(name = "test", internal = false, startAction = {
            setAttribute("key", "value")
            setAttribute("count", 3L)
            setAttribute("flag", true)
            setAttribute("password", "hunter2")
            addLink(linked, mapOf("link-key" to "link-value", "link-flag" to true))
        })
        assertTrue(span.isRecording)

        val attrs = sampledAttributes.last()
        assertEquals("value", attrs["key"])
        assertEquals(3L, attrs["count"])
        assertEquals(true, attrs["flag"])
        assertEquals("****", attrs["password"])
        val link = sampledLinks.last().single()
        assertEquals(linked.spanId, link.spanContext.spanId)
        assertEquals("link-value", link.attributes["link-key"])
        assertEquals(true, link.attributes["link-flag"])

        val payloadAttrs = checkNotNull(span.snapshot()?.attributes).associate { it.key to it.data }
        assertEquals("3", payloadAttrs["count"])
        assertEquals("true", payloadAttrs["flag"])

        assertTrue(span.end())
        val exported = endedSpans.single { it.name == "test" }
        assertEquals("value", exported.attributes["key"])
        assertEquals(3L, exported.attributes["count"])
        assertEquals(true, exported.attributes["flag"])
        assertEquals(1, exported.links.size)
    }

    @Test
    fun `sampler and onStart see attributes and links set when the OTel tracer creates a span`() {
        val tracer = EmbTracer(
            impl = openTelemetry.getTracer("test"),
            openTelemetry = openTelemetry,
            spanService = spanService,
            clock = FakeOtelKotlinClock(clock),
            errorHandler = errorHandler,
        )
        val linked = tracer.startSpan("linked")
        val span = tracer.startSpan("test") {
            setStringAttribute("key", "value")
            setLongListAttribute("counts", listOf(1L, 2L))
            setStringAttribute("password", "hunter2")
            addLink(linked.spanContext) { setBooleanAttribute("link-flag", true) }
        }
        assertTrue(span.isRecording())

        listOf(sampledAttributes.last(), attributesOnStart.last()).forEach { attrs ->
            assertEquals("value", attrs["key"])
            assertEquals(listOf(1L, 2L), attrs["counts"])
            assertEquals("****", attrs["password"])
        }
        listOf(sampledLinks.last(), linksOnStart.last()).forEach { links ->
            val link = links.single()
            assertEquals(linked.spanContext.spanId, link.spanContext.spanId)
            assertEquals(true, link.attributes["link-flag"])
        }

        span.end()
        val exported = endedSpans.single { it.name == "test" }
        assertEquals("value", exported.attributes["key"])
        assertEquals(1, exported.links.size)
    }

    @Test
    fun `start without action passes nothing extra to sampler`() {
        spanService.startSpan(name = "test", internal = false)
        assertEquals(emptyList<SpanLinkData>(), sampledLinks.single())
        assertTrue(sampledAttributes.single().keys.none { it == "key" })
    }

    @Test
    fun `throwing start action keeps what it set before throwing`() {
        val linked = spanService.startSpan(name = "linked", internal = false)
        val span = spanService.startSpan(name = "test", internal = false, startAction = {
            setAttribute("key", "value")
            addLink(linked)
            error("boom")
        })
        assertTrue(span.isRecording)
        assertEquals("value", sampledAttributes.last()["key"])
        assertEquals(linked.spanId, sampledLinks.last().single().spanContext.spanId)

        assertTrue(span.end())
        val exported = endedSpans.single { it.name == "test" }
        assertEquals("value", exported.attributes["key"])
        assertEquals(linked.spanId, exported.links.single().spanContext.spanId)
        assertEquals("boom", errorHandler.warningMessages.single().throwable?.message)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `start action respects attribute limits`() {
        val max = DataValidator(telemetryService = FakeInternalTelemetryService()).otelLimitsConfig.getMaxCustomAttributeCount()
        val action: SpanStartDsl.() -> Unit = {
            repeat(max + 5) { setAttribute("key$it", "value") }
            setAttribute("key0", "updated")
        }
        spanService.startSpan(name = "test", internal = false, startAction = action)
        assertEquals(max, sampledAttributes.single().keys.count { it.startsWith("key") })
        assertEquals("updated", sampledAttributes.single()["key0"])
    }

    private inner class CapturingSampler(private val delegate: Sampler) : Sampler {
        override val description: String = "capturing"

        override fun shouldSample(
            context: Context,
            traceIdBytes: ByteArray,
            name: String,
            spanKind: SpanKind,
            attributes: AttributeContainer,
            links: List<SpanLink>,
        ): SamplingResult {
            sampledAttributes.add(attributes.attributes.toMap())
            sampledLinks.add(links.toList())
            return delegate.shouldSample(context, traceIdBytes, name, spanKind, attributes, links)
        }
    }
}
