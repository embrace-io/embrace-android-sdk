package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.internal.otel.createSdkOtelInstance
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.loadOtelSdkFactories
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.opentelemetry.kotlin.getTracer
import io.opentelemetry.kotlin.tracing.SpanContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
internal class RedTeamInvalidLinkAndAutoTerminationTest(
    private val otelSdkMode: OtelSdkMode,
) {

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }

    private lateinit var fakeClock: FakeClock
    private lateinit var spanExporter: FakeSpanExporter
    private lateinit var spanRepository: SpanRepository
    private lateinit var spanService: SpanServiceImpl
    private lateinit var dataValidator: DataValidator

    @Before
    fun setup() {
        fakeClock = FakeClock()
        val otelClock = FakeOtelKotlinClock(fakeClock)
        spanExporter = FakeSpanExporter()
        val otel = createSdkOtelInstance(
            clock = otelClock,
            useKotlinSdk = otelSdkMode.useKotlinSdk,
            sdkFactories = loadOtelSdkFactories(FakeErrorHandler()),
            tracerProvider = {
                export {
                    EmbraceSpanProcessor(
                        sessionIdsProvider = { null },
                        processIdentifier = "test-process",
                        spanExporter = spanExporter,
                    )
                }
            },
        )
        spanRepository = SpanRepository(FakeErrorHandler(throwOnSdkError = false))
        dataValidator = DataValidator(telemetryService = FakeInternalTelemetryService())
        val factory = EmbraceSpanFactoryImpl(
            openTelemetryClock = otelClock,
            spanRepository = spanRepository,
            dataValidator = dataValidator,
            telemetryService = FakeInternalTelemetryService(),
            errorHandler = FakeErrorHandler(throwOnSdkError = false),
        )
        spanService = SpanServiceImpl(
            spanRepository = spanRepository,
            dataValidator = dataValidator,
            canStartNewSpan = { _, _ -> true },
            embraceSpanFactory = factory,
            tracer = otel.getTracer("test"),
            openTelemetry = otel,
        )
    }

    @Test
    fun `invalid link with attributes is exported when addLink returns true`() {
        val span = spanService.startSpan(name = "span", internal = false)
        assertTrue(span.addLink(invalidEmbraceSpanContext, mapOf("key" to "value")))
        assertTrue(span.end())

        // Fails in COMPAT mode: opentelemetry-java drops all invalid links even with attributes.
        assertEquals(1, spanExporter.exportedSpans.single().links.size)
    }

    @Test
    fun `invalid link with trace state is exported when addLink returns true`() {
        val invalidWithTraceState = SpanContext.create("0".repeat(32), "0".repeat(16)) {
            traceState { put("vendor", "value") }
        }.toEmbraceSpanContext()
        val span = spanService.startSpan(name = "span", internal = false)
        assertTrue(span.addLink(invalidWithTraceState))
        assertTrue(span.end())

        // Fails in COMPAT mode: opentelemetry-java drops all invalid links even with trace state.
        assertEquals(1, spanExporter.exportedSpans.single().links.size)
    }

    @Test
    fun `invalid link with only an empty attribute key is rejected without using a slot`() {
        val span = spanService.startSpan(name = "span", internal = false)
        repeat(dataValidator.otelLimitsConfig.getMaxCustomLinkCount()) {
            assertFalse(span.addLink(invalidEmbraceSpanContext, mapOf("" to "value")))
        }
        assertTrue(span.addLink(FakeEmbraceSdkSpan.stopped()))
        assertTrue(span.end())
        assertEquals(1, spanExporter.exportedSpans.single().links.size)
    }

    @Test
    fun `child span with OnBackground under a None or Timeout parent is terminated on background`() {
        val noneParent = spanService.startSpan(
            name = "parent-none",
            internal = false,
            autoTerminationMode = AutoTerminationMode.None,
        )
        val childUnderNone = spanService.startSpan(
            name = "child-under-none",
            parent = noneParent,
            internal = false,
            autoTerminationMode = AutoTerminationMode.OnBackground,
        )
        val timeoutParent = spanService.startSpan(
            name = "parent-timeout",
            internal = false,
            autoTerminationMode = AutoTerminationMode.Timeout(60_000L),
        )
        val childUnderTimeout = spanService.startSpan(
            name = "child-under-timeout",
            parent = timeoutParent,
            internal = false,
            autoTerminationMode = AutoTerminationMode.OnBackground,
        )

        fakeClock.tick(100)
        spanRepository.autoTerminateEmbraceSpans(fakeClock.now())

        assertTrue(noneParent.isRecording)
        assertTrue(timeoutParent.isRecording)
        assertFalse(childUnderNone.isRecording)
        assertFalse(childUnderTimeout.isRecording)
    }
}
