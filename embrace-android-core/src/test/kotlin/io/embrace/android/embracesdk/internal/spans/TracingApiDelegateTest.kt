@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.spans

import io.embrace.android.embracesdk.assertions.assertError
import io.embrace.android.embracesdk.assertions.assertIsTypePerformance
import io.embrace.android.embracesdk.assertions.assertNotPrivateSpan
import io.embrace.android.embracesdk.assertions.assertSuccessful
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.injection.TestInitServices
import io.embrace.android.embracesdk.fixtures.TOO_LONG_SPAN_NAME
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.id.OtelIds
import io.embrace.android.embracesdk.internal.otel.spans.NoopEmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.otel.spans.SpanService
import io.embrace.android.embracesdk.internal.otel.spans.toEmbraceSpanContext
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.spans.EmbraceSpanEvent
import io.embrace.android.embracesdk.spans.ErrorCode
import io.embrace.android.embracesdk.spans.TracingApi
import io.opentelemetry.kotlin.tracing.createSpanContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
internal class TracingApiDelegateTest(
    private val otelSdkMode: OtelSdkMode,
) {

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()

        private const val REMOTE_TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
        private const val REMOTE_SPAN_ID = "00f067aa0ba902b7"
    }
    private lateinit var spanRepository: SpanRepository
    private lateinit var spanService: SpanService
    private lateinit var tracer: TracingApi
    private val clock = FakeClock()

    @Before
    fun setup() {
        val initServices = TestInitServices(clock = clock, otelSdkMode = otelSdkMode)
        spanRepository = initServices.otelStack.spanRepository
        spanService = initServices.otelStack.spanService
        initServices.otelStack.currentSessionPartSpan.initializeService(clock.now())
        tracer = initServices.otelStack.tracingApi
        spanRepository.flushOtelSpans()
    }

    @Test
    @Suppress("DEPRECATION")
    fun `create and use EmbraceSpan using public interface`() {
        val embraceSpan = checkNotNull(tracer.createSpan(name = "test-span"))
        assertNotNull(embraceSpan)
        assertTrue(embraceSpan.start())
        assertTrue(embraceSpan.end())
        verifyPublicSpan("test-span")
    }

    @Test
    @Suppress("DEPRECATION")
    fun `start and stop EmbraceSpan with specific timestamps`() {
        val embraceSpan = checkNotNull(tracer.createSpan(name = "test-span"))
        assertNotNull(embraceSpan)
        val expectedStartTimeMs = clock.now() - 1L
        val expectedEndTimeMs = clock.now() + 2L
        assertTrue(embraceSpan.start(startTimeMs = expectedStartTimeMs))
        assertTrue(embraceSpan.end(endTimeMs = expectedEndTimeMs))
        with(verifyPublicSpan("test-span")) {
            assertEquals(expectedStartTimeMs, startTimeNanos?.nanosToMillis())
            assertEquals(expectedEndTimeMs, endTimeNanos?.nanosToMillis())
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `stop EmbraceSpan with different error codes`() {
        ErrorCode.entries.forEach { errorCode ->
            val embraceSpan = checkNotNull(tracer.createSpan(name = "test-span"))
            assertNotNull(embraceSpan)
            assertTrue(embraceSpan.start())
            assertTrue(embraceSpan.end(errorCode))
            verifyPublicSpan(name = "test-span", errorCode = errorCode)
            spanRepository.flushOtelSpans()
        }
    }

    @Test
    fun `start a span directly`() {
        spanRepository.flushOtelSpans()
        val parent = checkNotNull(tracer.startSpan(name = "test-span"))
        clock.tick(20L)
        val childStartTimeMs = clock.now() - 10L
        val child = checkNotNull(
            tracer.startSpan(
                name = "child-span",
                parent = parent,
                startTimeMs = childStartTimeMs,
            ),
        )
        assertTrue(parent.end())
        assertTrue(child.end())
        val spans = spanRepository.flushOtelSpans()
        assertEquals(2, spans.size)
        assertEquals(childStartTimeMs, spans[1].startTimeNanos?.nanosToMillis())
    }

    @Test
    fun `remote span context can be the parent of new spans`() {
        val remote = createSpanContext(REMOTE_TRACE_ID, REMOTE_SPAN_ID) { isSampled = true }.toEmbraceSpanContext()
        spanRepository.flushOtelSpans()

        assertTrue(tracer.startSpan(name = "started", parent = remote).end())
        tracer.recordSpan(name = "recorded", parent = remote) {}
        assertTrue(
            tracer.recordCompletedSpan(name = "completed", startTimeMs = clock.now(), endTimeMs = clock.now() + 1, parent = remote),
        )

        val spans = spanRepository.flushOtelSpans().filter { it.name in setOf("started", "recorded", "completed") }
        assertEquals(3, spans.size)
        spans.forEach {
            assertEquals(REMOTE_TRACE_ID, it.traceId)
            assertEquals(REMOTE_SPAN_ID, it.parentSpanId)
        }
    }

    @Test
    fun `span is its own span context`() {
        @Suppress("DEPRECATION")
        val notStarted = tracer.createSpan(name = "not-started")
        assertFalse(notStarted.isValid)
        assertEquals("0".repeat(32), notStarted.traceId)
        assertEquals("0".repeat(16), notStarted.spanId)

        val span = tracer.startSpan(name = "started")
        val context = span.spanContext
        assertTrue(span.isValid)
        assertEquals(context.traceId, span.traceId)
        assertEquals(context.spanId, span.spanId)
        assertTrue(context.spanIdBytes.contentEquals(span.spanIdBytes))
        assertFalse(tracer.startSpan(name = "child").addLink(notStarted))
        assertTrue(tracer.startSpan(name = "linker").addLink(span))
    }

    @Test
    fun `start a span with a start action`() {
        val linked = checkNotNull(tracer.startSpan(name = "linked-span"))
        val span = tracer.startSpan(name = "test-span") {
            setAttribute("key", "value")
            addLink(linked)
        }
        assertTrue(span.end())
        assertTrue(linked.end())
        val spans = spanRepository.flushOtelSpans()
        with(spans.single { it.name == "test-span" }) {
            assertEquals("value", attributes?.findAttributeValue("key"))
            assertEquals(1, links?.count { it.spanId == linked.spanId })
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `start action on a span that cannot start returns noop`() {
        val notStartedParent = checkNotNull(tracer.createSpan(name = "test-span"))
        val span = tracer.startSpan(name = "child-span", parent = notStartedParent) {
            setAttribute("key", "value")
        }
        assertEquals(NoopEmbraceSdkSpan, span)
    }

    @Test
    fun `long span names truncated`() {
        assertNotNull(tracer.startSpan(name = TOO_LONG_SPAN_NAME))
    }

    @Test
    @Suppress("DEPRECATION")
    fun `cannot start a span if given parent has not started`() {
        val notStartedParent = checkNotNull(tracer.createSpan(name = "test-span"))
        assertEquals(NoopEmbraceSdkSpan, tracer.startSpan(name = "child-span", notStartedParent))
    }

    @Test
    @Suppress("DEPRECATION")
    fun `record lambda running as span`() {
        val expectedAttributes = mapOf(
            Pair("attribute1", "value1"),
            Pair("attribute2", "value2"),
        )

        val expectedEvents: List<EmbraceSpanEvent> =
            listOfNotNull(
                EmbraceSpanEvent.create(name = "event1", timestampMs = 1_000_000L.nanosToMillis(), expectedAttributes),
                EmbraceSpanEvent.create(name = "event2", timestampMs = 5_000_000L.nanosToMillis(), expectedAttributes),
            )

        val parentSpan = checkNotNull(tracer.createSpan(name = "parent-span"))
        parentSpan.start()
        val returnThis = 1881L
        val expectedStartTimeMs = clock.now()
        val lambdaReturn = tracer.recordSpan(
            name = "lambda-test-span",
            parent = parentSpan,
            configure = { expectedAttributes.forEach { setAttribute(it.key, it.value) } },
        ) { span ->
            expectedEvents.forEach { span.addEvent(it.name, it.timestampNanos.nanosToMillis(), it.attributes) }
            clock.tick(10)
            returnThis
        }
        val expectedEndTimeMs = clock.now()
        with(verifyPublicSpan(name = "lambda-test-span", traceRoot = false)) {
            assertEquals(expectedStartTimeMs, startTimeNanos?.nanosToMillis())
            assertEquals(expectedEndTimeMs, endTimeNanos?.nanosToMillis())
            expectedAttributes.forEach {
                assertEquals(it.value, attributes?.findAttributeValue(it.key))
            }
            assertEquals(expectedEvents.map(EmbraceSpanEvent::toEmbracePayload), events)
        }
        assertEquals(returnThis, lambdaReturn)
    }

    @Test
    fun `deprecated recordSpan with attributes and events forwards to configure`() {
        val expectedAttributes = mapOf("attribute1" to "value1")
        val expectedEvents = listOfNotNull(
            EmbraceSpanEvent.create(name = "event1", timestampMs = 1_000_000L.nanosToMillis(), expectedAttributes),
        )
        val parentSpan = tracer.startSpan(name = "parent-span")

        val lambdaReturn = tracer.recordSpan(
            name = "deprecated-lambda-span",
            parent = parentSpan,
            attributes = expectedAttributes,
            events = expectedEvents,
        ) {
            clock.tick(10)
            1881L
        }

        with(verifyPublicSpan(name = "deprecated-lambda-span", traceRoot = false)) {
            assertEquals("value1", attributes?.findAttributeValue("attribute1"))
            assertEquals(expectedEvents.map(EmbraceSpanEvent::toEmbracePayload), events)
        }
        assertEquals(1881L, lambdaReturn)
    }

    @Test
    fun `record basic completed span`() {
        val expectedName = "test-span"
        val expectedStartTimeMs = clock.now()
        val expectedEndTimeMs = expectedStartTimeMs + 100L

        assertTrue(
            tracer.recordCompletedSpan(
                name = expectedName,
                startTimeMs = expectedStartTimeMs,
                endTimeMs = expectedEndTimeMs,
            ),
        )

        with(verifyPublicSpan(expectedName)) {
            assertEquals(expectedStartTimeMs, startTimeNanos?.nanosToMillis())
            assertEquals(expectedEndTimeMs, endTimeNanos?.nanosToMillis())
        }
    }

    @Test
    fun `record basic failed span`() {
        val expectedName = "test-span"
        val expectedStartTimeMs = clock.now()
        val expectedEndTimeMs = expectedStartTimeMs + 100L

        assertTrue(
            tracer.recordCompletedSpan(
                name = expectedName,
                startTimeMs = expectedStartTimeMs,
                endTimeMs = expectedEndTimeMs,
                errorCode = ErrorCode.Failure,
            ),
        )

        with(verifyPublicSpan(expectedName, true, ErrorCode.Failure)) {
            assertEquals(expectedStartTimeMs, startTimeNanos?.nanosToMillis())
            assertEquals(expectedEndTimeMs, endTimeNanos?.nanosToMillis())
            assertTrue(status == Span.Status.Error)
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `record completed child span`() {
        val parentSpan = checkNotNull(tracer.createSpan(name = "parent-span"))
        parentSpan.start()
        val expectedName = "child-span"
        val expectedStartTimeMs = clock.now()
        val expectedEndTimeMs = expectedStartTimeMs + 100L

        assertTrue(
            tracer.recordCompletedSpan(
                name = expectedName,
                startTimeMs = expectedStartTimeMs,
                endTimeMs = expectedEndTimeMs,
                parent = parentSpan,
            ),
        )

        with(verifyPublicSpan(expectedName, false)) {
            assertEquals(expectedStartTimeMs, startTimeNanos?.nanosToMillis())
            assertEquals(expectedEndTimeMs, endTimeNanos?.nanosToMillis())
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `record completed abandoned child span`() {
        val parentSpan = checkNotNull(tracer.createSpan(name = "parent-span"))
        parentSpan.start()
        val expectedName = "test-span"
        val expectedStartTimeMs = clock.now()
        val expectedEndTimeMs = expectedStartTimeMs + 100L

        assertTrue(
            tracer.recordCompletedSpan(
                name = expectedName,
                startTimeMs = expectedStartTimeMs,
                endTimeMs = expectedEndTimeMs,
                parent = parentSpan,
                errorCode = ErrorCode.UserAbandon,
            ),
        )

        with(verifyPublicSpan(expectedName, false, ErrorCode.UserAbandon)) {
            assertEquals(expectedStartTimeMs, startTimeNanos?.nanosToMillis())
            assertEquals(expectedEndTimeMs, endTimeNanos?.nanosToMillis())
            assertTrue(status == Span.Status.Error)
        }
    }

    @Test
    fun `record span with an action and span parameter`() {
        val linked = checkNotNull(tracer.startSpan(name = "linked-span"))
        val result = tracer.recordSpan(
            name = "test-span",
            configure = {
                setAttribute("key", "value")
                addLink(linked)
            },
        ) { span ->
            assertTrue(span.isRecording)
            assertTrue(span.addEvent("event", clock.now()))
            span.spanId
        }
        assertTrue(linked.end())
        with(spanRepository.flushOtelSpans().single { it.name == "test-span" }) {
            assertEquals(spanId, result)
            assertEquals("value", attributes?.findAttributeValue("key"))
            assertEquals(1, links?.count { it.spanId == linked.spanId })
            assertEquals("event", events?.single()?.name)
        }
    }

    @Test
    fun `record completed span with an action`() {
        val linked = checkNotNull(tracer.startSpan(name = "linked-span"))
        val startTimeMs = clock.now()
        assertTrue(
            tracer.recordCompletedSpan(name = "test-span", startTimeMs = startTimeMs, endTimeMs = startTimeMs + 100L) {
                setAttribute("key", "value")
                addEvent("event", startTimeMs + 10L, mapOf("a" to "b"))
                addLink(linked)
            },
        )
        assertTrue(linked.end())
        with(spanRepository.flushOtelSpans().single { it.name == "test-span" }) {
            assertEquals(startTimeMs + 100L, endTimeNanos?.nanosToMillis())
            assertEquals("value", attributes?.findAttributeValue("key"))
            assertEquals(1, links?.count { it.spanId == linked.spanId })
            with(checkNotNull(events?.single())) {
                assertEquals("event", name)
                assertEquals(startTimeMs + 10L, timestampNanos?.nanosToMillis())
            }
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `record completed span with all the fixings`() {
        val expectedName = "test-span"
        val expectedStartTimeMs = clock.now()
        val expectedEndTimeMs = expectedStartTimeMs + 100L
        val expectedAttributes = mapOf(
            Pair("attribute1", "value1"),
            Pair("attribute2", "value2"),
        )
        val expectedEvents: List<EmbraceSpanEvent> =
            listOfNotNull(
                EmbraceSpanEvent.create(name = "event1", timestampMs = 1_000_000L.nanosToMillis(), expectedAttributes),
                EmbraceSpanEvent.create(name = "event2", timestampMs = 5_000_000L.nanosToMillis(), expectedAttributes),
            )

        assertTrue(
            tracer.recordCompletedSpan(
                name = expectedName,
                startTimeMs = expectedStartTimeMs,
                endTimeMs = expectedEndTimeMs,
                attributes = expectedAttributes,
                events = expectedEvents,
            ),
        )

        with(verifyPublicSpan(expectedName)) {
            assertEquals(expectedStartTimeMs, startTimeNanos?.nanosToMillis())
            assertEquals(expectedEndTimeMs, endTimeNanos?.nanosToMillis())
            expectedAttributes.forEach {
                assertEquals(it.value, attributes?.findAttributeValue(it.key))
            }
            assertEquals(expectedEvents.map(EmbraceSpanEvent::toEmbracePayload), events)
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `get same EmbraceSpan using spanId`() {
        val embraceSpan = checkNotNull(spanService.createSpan("test-span"))
        assertTrue(embraceSpan.start())
        val spanId = checkNotNull(embraceSpan.spanId)
        val spanFromTracer = checkNotNull(tracer.getSpan(spanId))
        assertSame(spanFromTracer, embraceSpan)
    }

    @Test
    fun `event timestamp will be converted to millis if an inappropriate value detected`() {
        spanRepository.flushOtelSpans()
        val span = checkNotNull(tracer.startSpan(name = "my-span"))
        val eventTimeNanos = clock.now().millisToNanos()
        clock.tick(10L)
        assertTrue(span.addEvent(name = "first event", timestampMs = eventTimeNanos, attributes = emptyMap()))
        assertTrue(
            span.addEvent(
                name = "second event",
                timestampMs = eventTimeNanos,
                attributes = mapOf("key" to "value"),
            ),
        )
        assertTrue(span.end())
        with(verifyPublicSpan("my-span")) {
            assertEquals(2, events?.size)
            assertEquals(eventTimeNanos, events?.get(0)?.timestampNanos)
            assertEquals(eventTimeNanos, events?.get(1)?.timestampNanos)
        }
    }

    @Test
    fun `start and stop span with nanosecond timestamp`() {
        spanRepository.flushOtelSpans()
        val expectedStartTimeNanos = clock.now().millisToNanos()
        val span = checkNotNull(
            tracer.startSpan(
                name = "fallback-span",
                parent = null,
                startTimeMs = expectedStartTimeNanos,
            ),
        )
        clock.tick(10L)
        val expectedEndTimeNanos = clock.now().millisToNanos()
        assertTrue(span.end(endTimeMs = expectedEndTimeNanos))
        with(verifyPublicSpan("fallback-span")) {
            assertEquals(expectedStartTimeNanos, startTimeNanos)
            assertEquals(expectedEndTimeNanos, endTimeNanos)
        }
    }

    @Test
    fun `recording completed spans fallback normalizes timestamps to millis when appropriate`() {
        val expectedName = "test-span"
        val expectedStartTimeNanos = clock.now().millisToNanos()
        val expectedEndTimeNanos = expectedStartTimeNanos + 100L.millisToNanos()

        assertTrue(
            tracer.recordCompletedSpan(
                name = expectedName,
                startTimeMs = expectedStartTimeNanos,
                endTimeMs = expectedEndTimeNanos,
            ),
        )

        with(verifyPublicSpan(expectedName)) {
            assertEquals(expectedStartTimeNanos, startTimeNanos)
            assertEquals(expectedEndTimeNanos, endTimeNanos)
        }
    }

    private fun verifyPublicSpan(
        name: String,
        traceRoot: Boolean = true,
        errorCode: ErrorCode? = null,
    ): Span {
        val currentSpans = spanRepository.completedOtelSpans()
        assertEquals(1, currentSpans.size)
        val currentSpan = currentSpans[0]
        assertEquals(name, currentSpan.name)
        currentSpan.assertIsTypePerformance()
        if (traceRoot) {
            assertEquals(OtelIds.INVALID_SPAN_ID, currentSpan.parentSpanId)
        } else {
            assertNotNull(currentSpan.parentSpanId)
        }
        if (errorCode == null) {
            currentSpan.assertSuccessful()
        } else {
            currentSpan.assertError(errorCode)
        }
        currentSpan.assertNotPrivateSpan()
        return currentSpan
    }
}
