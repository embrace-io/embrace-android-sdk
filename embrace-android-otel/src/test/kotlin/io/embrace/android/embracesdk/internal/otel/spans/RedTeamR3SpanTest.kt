package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.internal.otel.createSdkOtelInstance
import io.embrace.android.embracesdk.internal.otel.impl.EmbTracerProvider
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.loadOtelSdkFactories
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.getTracer
import io.opentelemetry.kotlin.propagation.TextMapSetter
import io.opentelemetry.kotlin.tracing.Span
import io.opentelemetry.kotlin.tracing.StatusData
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Red-team tests (run android-9.5.0-to-ccff0cb-r3, area: public API and OTel layer).
 * Each test states the expected behavior and fails at ccff0cb51.
 */
@RunWith(Parameterized::class)
internal class RedTeamR3SpanTest(
    private val otelSdkMode: OtelSdkMode,
) {

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }

    private val clock = FakeClock()
    private val endedSpans = mutableListOf<ReadableSpan>()
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private lateinit var openTelemetry: OpenTelemetry
    private lateinit var spanRepository: SpanRepository
    private lateinit var spanService: SpanServiceImpl
    private lateinit var tracerProvider: EmbTracerProvider

    @Before
    fun setup() {
        val otelClock = FakeOtelKotlinClock(clock)
        openTelemetry = createSdkOtelInstance(
            clock = otelClock,
            useKotlinSdk = otelSdkMode.useKotlinSdk,
            sdkFactories = loadOtelSdkFactories(FakeErrorHandler()),
            tracerProvider = {
                export { FakeSpanProcessor(onEndAction = { endedSpans.add(it) }) }
            },
        )
        spanRepository = SpanRepository(FakeErrorHandler())
        spanService = SpanServiceImpl(
            spanRepository = spanRepository,
            dataValidator = DataValidator(telemetryService = FakeInternalTelemetryService()),
            canStartNewSpan = { _, _ -> true },
            embraceSpanFactory = EmbraceSpanFactoryImpl(
                openTelemetryClock = otelClock,
                spanRepository = spanRepository,
                dataValidator = DataValidator(telemetryService = FakeInternalTelemetryService()),
                telemetryService = FakeInternalTelemetryService(),
                errorHandler = errorHandler,
            ),
            tracer = openTelemetry.getTracer("test"),
            openTelemetry = openTelemetry,
        )
        tracerProvider = EmbTracerProvider(openTelemetry, { spanService }, otelClock, errorHandler)
    }

    @Test
    fun `a child set to end on background ends when its parent is not set to`() {
        val root = spanService.startSpan(name = "root", internal = false)
        val child = spanService.startSpan(
            name = "child",
            parent = root,
            internal = false,
            autoTerminationMode = AutoTerminationMode.OnBackground,
        )
        val lonely = spanService.startSpan(
            name = "lonely",
            internal = false,
            autoTerminationMode = AutoTerminationMode.OnBackground,
        )
        assertTrue(child.isRecording)

        spanRepository.autoTerminateEmbraceSpans(clock.now())

        // control: a root span with the same mode is ended
        assertFalse(lonely.isRecording)
        // the parent did not ask to be ended
        assertTrue(root.isRecording)
        // AutoTerminationMode.OnBackground: "The span will terminate when the app goes to the background"
        assertFalse("child with OnBackground is still recording after the app backgrounded", child.isRecording)
    }

    @Test
    fun `a span set to error after ok is not exported as ok with a failure error code`() {
        val tracer = tracerProvider.getTracer("external")
        val span = tracer.startSpan("ok-then-error")
        span.setStatus(StatusData.Ok)
        span.setStatus(StatusData.Error("late"))
        span.end()

        val exported = endedSpans.single { it.name == "ok-then-error" }
        val exportedAsError = exported.status is StatusData.Error
        val hasErrorCode = exported.attributes["emb.error_code"] != null
        assertEquals(
            "status=${exported.status} emb.error_code=${exported.attributes["emb.error_code"]}",
            exportedAsError,
            hasErrorCode,
        )
    }

    @Test
    fun `a span set to unset after error is not exported as an error without an error code`() {
        val tracer = tracerProvider.getTracer("external")
        val span = tracer.startSpan("error-then-unset")
        span.setStatus(StatusData.Error("failed"))
        span.setStatus(StatusData.Unset)
        span.end()

        val exported = endedSpans.single { it.name == "error-then-unset" }
        val exportedAsError = exported.status is StatusData.Error
        val hasErrorCode = exported.attributes["emb.error_code"] != null
        assertEquals(
            "status=${exported.status} emb.error_code=${exported.attributes["emb.error_code"]}",
            exportedAsError,
            hasErrorCode,
        )
    }

    @Test
    fun `instrumentation scope attributes passed to getTracer reach the exported span`() {
        // opentelemetry-kotlin's compat implementation does not carry scope attributes at all
        assumeTrue(otelSdkMode.useKotlinSdk)

        // control: the SDK underneath keeps them
        openTelemetry.tracerProvider
            .getTracer("direct.lib", "1.0") { setStringAttribute("scope.attr", "x") }
            .startSpan("direct")
            .end()
        assertEquals("x", endedSpans.single { it.name == "direct" }.instrumentationScopeInfo.attributes["scope.attr"])

        tracerProvider
            .getTracer("my.lib", "1.0") { setStringAttribute("scope.attr", "x") }
            .startSpan("via-embrace")
            .end()
        val scope = endedSpans.single { it.name == "via-embrace" }.instrumentationScopeInfo
        assertEquals("my.lib", scope.name)
        assertEquals("x", scope.attributes["scope.attr"])
    }

    @Test
    fun `tracers that differ by scope attributes are different tracers`() {
        assumeTrue(otelSdkMode.useKotlinSdk)
        val one = tracerProvider.getTracer("same") { setStringAttribute("who", "one") }
        val two = tracerProvider.getTracer("same") { setStringAttribute("who", "two") }
        assertNotSame(one, two)
        two.startSpan("from-two").end()
        assertEquals("two", endedSpans.single { it.name == "from-two" }.instrumentationScopeInfo.attributes["who"])
        assertNull(errorHandler.sdkErrorMessages.firstOrNull())
    }

    /**
     * createSdkOtelInstance is what OtelSdkWrapper builds the SDK's OpenTelemetry with, and it configures no propagator.
     */
    @Test
    fun `the OpenTelemetry instance injects a traceparent for a recording span`() {
        val span = tracerProvider.getTracer("external").startSpan("outgoing")
        assertTrue(span.isRecording())
        val headers = mutableMapOf<String, String>()
        openTelemetry.propagator.inject(
            Span.storeInContext(Context.root(), span),
            headers,
            object : TextMapSetter<MutableMap<String, String>> {
                override fun set(carrier: MutableMap<String, String>, key: String, value: String) {
                    carrier[key] = value
                }
            },
        )
        span.end()
        assertTrue("propagator fields=${openTelemetry.propagator.fields()} injected=$headers", headers.containsKey("traceparent"))
    }
}
