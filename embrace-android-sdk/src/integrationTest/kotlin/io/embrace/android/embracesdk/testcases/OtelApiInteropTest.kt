package io.embrace.android.embracesdk.testcases

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.findCustomLinks
import io.embrace.android.embracesdk.context.SpanContext
import io.embrace.android.embracesdk.internal.instrumentation.network.NetworkRequestDataSource
import io.embrace.android.embracesdk.internal.instrumentation.network.RequestEndData
import io.embrace.android.embracesdk.internal.instrumentation.network.RequestStartData
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.toStringMap
import io.embrace.android.embracesdk.otel.java.getJavaOpenTelemetry
import io.embrace.android.embracesdk.otel.java.toEmbraceSpanContext
import io.embrace.android.embracesdk.otel.kotlin.toEmbraceSpanContext
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.kotlin.aliases.OtelJavaAttributes
import io.opentelemetry.kotlin.aliases.OtelJavaContext
import io.opentelemetry.kotlin.aliases.OtelJavaSpan
import io.opentelemetry.kotlin.aliases.OtelJavaTextMapGetter
import io.opentelemetry.kotlin.context.currentContext
import io.opentelemetry.kotlin.context.rootContext
import io.opentelemetry.kotlin.propagation.createMapTextMapGetter
import io.opentelemetry.kotlin.propagation.createW3CTraceContextPropagator
import io.opentelemetry.kotlin.semconv.UrlAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * Sanity checks that each API surface the SDK offers apps exports spans and logs on both the Java and Kotlin SDK
 * implementations.
 *
 * A span and log are created using the Embrace SDK's own, opentelemetry-java, and opentelemetry-kotlin APIs. Each test
 * runs once per [OtelSdkMode], which controls whether the 'compat' or 'regular' mode of opentelemetry-kotlin is used.
 *
 * Assertions verify the exported OTLP is the same, barring minor differences.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class OtelApiInteropTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Test
    fun `java api`() {
        assertTelemetryExported { recordJavaApiTelemetry() }
    }

    @Test
    fun `kotlin api`() {
        assertTelemetryExported { recordKotlinApiTelemetry() }
    }

    @Test
    fun `embrace api`() {
        assertTelemetryExported { recordEmbraceApiTelemetry() }
    }

    @Test
    fun `java span contexts work as embrace parents and links`() {
        assertAdaptedSpanContextsUsable(
            local = { embrace.getJavaOpenTelemetry().getTracer(TRACER_NAME).spanBuilder(SPAN).startSpan().spanContext.toEmbraceSpanContext() },
            remote = {
                val context = W3CTraceContextPropagator.getInstance().extract(OtelJavaContext.root(), TRACE_HEADERS, JavaMapGetter)
                OtelJavaSpan.fromContext(context).spanContext.toEmbraceSpanContext()
            },
        )
    }

    @Test
    fun `kotlin span contexts work as embrace parents and links`() {
        assertAdaptedSpanContextsUsable(
            local = { embrace.getOpenTelemetry().tracerProvider.getTracer(TRACER_NAME).startSpan(SPAN).spanContext.toEmbraceSpanContext() },
            remote = {
                val context = createW3CTraceContextPropagator().extract(rootContext(), TRACE_HEADERS, createMapTextMapGetter())
                context.span.spanContext.toEmbraceSpanContext()
            },
        )
    }

    private fun EmbraceActionInterface.recordJavaApiTelemetry() {
        val otel = embrace.getJavaOpenTelemetry()
        val span = otel.getTracer(TRACER_NAME).spanBuilder(SPAN).setAttribute(ATTR_KEY, ATTR_VALUE).startSpan()
        span.addEvent(EVENT, OtelJavaAttributes.builder().put(ATTR_KEY, ATTR_VALUE).build())
        span.makeCurrent().use {
            otel.logsBridge.get(LOGGER_NAME).logRecordBuilder()
                .setBody(LOG)
                .setAttribute(ATTR_KEY, ATTR_VALUE)
                .emit()
        }
        span.end()
    }

    private fun EmbraceActionInterface.recordKotlinApiTelemetry() {
        val otel = embrace.getOpenTelemetry()
        val span = otel.tracerProvider.getTracer(TRACER_NAME).startSpan(SPAN) {
            setStringAttribute(ATTR_KEY, ATTR_VALUE)
        }
        span.addEvent(EVENT) {
            setStringAttribute(ATTR_KEY, ATTR_VALUE)
        }
        val scope = currentContext().storeSpan(span).attach()
        otel.loggerProvider.getLogger(LOGGER_NAME).emit(body = LOG) {
            setStringAttribute(ATTR_KEY, ATTR_VALUE)
        }
        scope.detach()
        span.end()
    }

    /**
     * The Embrace SDK's own API has no concept of a current span, so the log is emitted while the span is open.
     */
    private fun EmbraceActionInterface.recordEmbraceApiTelemetry() {
        val span = checkNotNull(embrace.startSpan(SPAN))
        span.setAttribute(ATTR_KEY, ATTR_VALUE)
        span.addEvent(EVENT, attributes = mapOf(ATTR_KEY to ATTR_VALUE))
        embrace.logMessage(LOG, Severity.Info, mapOf(ATTR_KEY to ATTR_VALUE))
        span.end()
    }

    private fun assertTelemetryExported(action: EmbraceActionInterface.() -> Unit) {
        testRule.runTest(
            testCaseAction = {
                recordSession { action() }
            },
            otelExportAssertion = {
                val span = awaitSpans(1) { it.name == SPAN }.single()
                assertEquals(ATTR_VALUE, span.attributes.toStringMap()[ATTR_KEY])
                val event = span.events.single { it.name == EVENT }
                assertEquals(ATTR_VALUE, event.attributes.toStringMap()[ATTR_KEY])

                val log = awaitLogs(1) { it.bodyValue?.asString() == LOG }.single()
                assertEquals(ATTR_VALUE, log.attributes.toStringMap()[ATTR_KEY])
            },
        )
    }

    private fun assertAdaptedSpanContextsUsable(
        local: EmbraceActionInterface.() -> SpanContext,
        remote: EmbraceActionInterface.() -> SpanContext,
    ) {
        lateinit var localContext: SpanContext
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    localContext = local()
                    val remoteContext = remote()
                    assertTrue(remoteContext.isRemote)
                    embrace.startSpan("child", parent = localContext).end()
                    embrace.startSpan("remote-child", parent = remoteContext).end()
                    embrace.startSpan("linked").apply { addLink(localContext) }.end()
                    embrace.setNetworkSpanParent(localContext)
                    val dataSource = findDataSource<NetworkRequestDataSource>()
                    val id = checkNotNull(dataSource.startRequest(RequestStartData(URL, "GET", clock.now()))).id
                    dataSource.endRequest(RequestEndData(id, URL, clock.now(), clock.now(), 200))
                }
            },
            assertAction = {
                val spans = checkNotNull(getSingleSessionEnvelope().data.spans)
                val networkSpan = spans.single { it.attributes?.findAttributeValue(UrlAttributes.URL_FULL) == URL }
                listOf(spans.single { it.name == "child" }, networkSpan).forEach {
                    assertEquals(localContext.traceId, it.traceId)
                    assertEquals(localContext.spanId, it.parentSpanId)
                }
                with(spans.single { it.name == "remote-child" }) {
                    assertEquals(REMOTE_TRACE_ID, traceId)
                    assertEquals(REMOTE_SPAN_ID, parentSpanId)
                }
                val link = checkNotNull(spans.single { it.name == "linked" }.findCustomLinks()).single()
                assertEquals(localContext.traceId, link.traceId)
                assertEquals(localContext.spanId, link.spanId)
            },
        )
    }

    private object JavaMapGetter : OtelJavaTextMapGetter<Map<String, String>> {
        override fun get(carrier: Map<String, String>?, key: String): String? = carrier?.get(key)
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()

        private const val URL = "https://example.com/cart"
        private const val REMOTE_TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
        private const val REMOTE_SPAN_ID = "00f067aa0ba902b7"
        private val TRACE_HEADERS = mapOf("traceparent" to "00-$REMOTE_TRACE_ID-$REMOTE_SPAN_ID-01")

        private const val TRACER_NAME = "interop-tracer"
        private const val LOGGER_NAME = "interop-logger"
        private const val SPAN = "span"
        private const val EVENT = "event"
        private const val LOG = "log"
        private const val ATTR_KEY = "attr-key"
        private const val ATTR_VALUE = "attr-value"
    }
}
