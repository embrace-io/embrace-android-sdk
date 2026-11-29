package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.fakeOpenTelemetry
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.otel.createSdkOtelInstance
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanFactoryImpl
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanProcessor
import io.embrace.android.embracesdk.internal.otel.spans.OtelSpanStartArgs
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.state.StateNames
import io.opentelemetry.kotlin.getTracer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Runs on opentelemetry-kotlin's regular (pure Kotlin) implementation.
 */
internal class StateSpanLinkTest {

    private lateinit var state: StateFixture
    private lateinit var clock: FakeClock
    private lateinit var spanExporter: FakeSpanExporter
    private lateinit var factory: EmbraceSpanFactoryImpl
    private lateinit var tracer: io.opentelemetry.kotlin.tracing.Tracer
    private var base = 0L

    @Before
    fun setup() {
        state = StateFixture()
        clock = state.clock
        base = clock.now()
        spanExporter = FakeSpanExporter()
        val otelClock = FakeOtelKotlinClock(clock)
        tracer = createSdkOtelInstance(
            clock = otelClock,
            useKotlinSdk = true,
            tracerProvider = {
                export {
                    EmbraceSpanProcessor(
                        sessionIdsProvider = { null },
                        processIdentifier = "test-process",
                        spanExporter = spanExporter,
                    )
                }
            },
        ).getTracer("test-tracer")
        val telemetryService = FakeInternalTelemetryService()
        factory = EmbraceSpanFactoryImpl(
            openTelemetryClock = otelClock,
            spanRepository = SpanRepository(FakeErrorHandler()),
            dataValidator = DataValidator(telemetryService = telemetryService),
            telemetryService = telemetryService,
            errorHandler = FakeErrorHandler(),
            stateSource = state.recorder,
        )
    }

    @Test
    fun `a span that starts before any state has a value gets no start number but gets an end number if state changed`() {
        val span = newSpan()
        span.start()
        state.set("screen", "Home")
        clock.tick(10)
        span.stop()

        assertNull(span.storedValue(StateNames.SEQ))
        assertEquals("1", span.storedValue(StateNames.END_SEQ))
        assertNull(spanExporter.exportedSpans.single().attributes[StateNames.SEQ])
        assertEquals(1L, spanExporter.exportedSpans.single().attributes[StateNames.END_SEQ])
    }

    @Test
    fun `a span carries the snapshot number at its start and, if state changed, at its end`() {
        state.set("screen", "Home")
        state.set("theme", "dark")
        val span = newSpan()
        span.start()
        clock.tick(10)
        state.set("screen", "Settings")
        clock.tick(10)
        span.stop()

        assertEquals("2", span.storedValue(StateNames.SEQ))
        assertEquals("3", span.storedValue(StateNames.END_SEQ))
        val exported = spanExporter.exportedSpans.single().attributes
        assertEquals(2L, exported[StateNames.SEQ])
        assertEquals(3L, exported[StateNames.END_SEQ])
    }

    @Test
    fun `a span that sees no change has no end number`() {
        state.set("screen", "Home")
        val span = newSpan()
        span.start()
        clock.tick(10)
        span.stop()

        assertEquals("1", span.storedValue(StateNames.SEQ))
        assertNull(span.storedValue(StateNames.END_SEQ))
        assertEquals(1L, spanExporter.exportedSpans.single().attributes[StateNames.SEQ])
        assertNull(spanExporter.exportedSpans.single().attributes[StateNames.END_SEQ])
    }

    @Test
    fun `a span that starts before the retained history is not linked and gets no numbers`() {
        val oldStart = base - 1_000
        clock.tick(10)
        repeat(STATE_WINDOW_SIZE + 6) {
            state.set("screen", "value-$it")
            clock.tick(1)
        }
        val span = newSpan()
        span.start(startTimeMs = oldStart)
        clock.tick(10)
        state.set("screen", "last")
        span.stop()

        assertNull(span.storedValue(StateNames.SEQ))
        assertNull(span.storedValue(StateNames.END_SEQ))
        val exported = spanExporter.exportedSpans.single().attributes
        assertTrue(exported.keys.none { it.startsWith(StateNames.STEM) })
    }

    @Test
    fun `a span with explicit times gets the numbers for those times, not for the call time`() {
        clock.setCurrentTime(base + 10)
        state.set("screen", "one")
        clock.setCurrentTime(base + 20)
        state.set("screen", "two")
        clock.setCurrentTime(base + 30)
        state.set("screen", "three")
        clock.setCurrentTime(base + 40)

        val span = newSpan()
        span.start(startTimeMs = base + 15)
        span.stop(endTimeMs = base + 25)

        assertEquals("1", span.storedValue(StateNames.SEQ))
        assertEquals("2", span.storedValue(StateNames.END_SEQ))
        val exported = spanExporter.exportedSpans.single().attributes
        assertEquals(1L, exported[StateNames.SEQ])
        assertEquals(2L, exported[StateNames.END_SEQ])
    }

    @Test
    fun `a time equal to a change time counts as after the change`() {
        clock.setCurrentTime(base + 10)
        state.set("screen", "one")
        clock.setCurrentTime(base + 20)
        state.set("screen", "two")
        clock.setCurrentTime(base + 30)

        val span = newSpan()
        span.start(startTimeMs = base + 10)
        span.stop(endTimeMs = base + 20)

        assertEquals("1", span.storedValue(StateNames.SEQ))
        assertEquals("2", span.storedValue(StateNames.END_SEQ))
    }

    @Test
    fun `a running span's snapshot carries its start number`() {
        state.set("screen", "Home")
        val span = newSpan()
        span.start()
        clock.tick(10)
        state.set("screen", "Settings")

        assertEquals("1", span.storedValue(StateNames.SEQ))
        assertNull(span.storedValue(StateNames.END_SEQ))
    }

    private fun newSpan(): EmbraceSdkSpan = factory.create(
        OtelSpanStartArgs(
            name = "span",
            type = EmbType.Performance.Default,
            internal = false,
            private = false,
            tracer = tracer,
            openTelemetry = fakeOpenTelemetry(OtelSdkMode.REGULAR),
        ),
    )

    private fun EmbraceSdkSpan.storedValue(key: String): String? =
        checkNotNull(snapshot()).attributes.orEmpty().singleOrNull { it.key == key }?.data

    private companion object {
        const val STATE_WINDOW_SIZE = 64
    }
}
