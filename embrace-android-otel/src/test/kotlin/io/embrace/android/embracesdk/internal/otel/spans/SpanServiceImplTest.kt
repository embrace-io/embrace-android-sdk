package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.assertions.assertError
import io.embrace.android.embracesdk.assertions.assertIsPrivateSpan
import io.embrace.android.embracesdk.assertions.assertIsType
import io.embrace.android.embracesdk.assertions.assertIsTypePerformance
import io.embrace.android.embracesdk.assertions.assertNotPrivateSpan
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSessionIdsProvider
import io.embrace.android.embracesdk.fakes.FakeSpanService
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.fixtures.MAX_LENGTH_INTERNAL_SPAN_NAME
import io.embrace.android.embracesdk.fixtures.MAX_LENGTH_SPAN_NAME
import io.embrace.android.embracesdk.fixtures.TOO_LONG_ATTRIBUTE_KEY
import io.embrace.android.embracesdk.fixtures.TOO_LONG_ATTRIBUTE_VALUE
import io.embrace.android.embracesdk.fixtures.TOO_LONG_INTERNAL_SPAN_NAME
import io.embrace.android.embracesdk.fixtures.TOO_LONG_SPAN_NAME
import io.embrace.android.embracesdk.fixtures.maxSizeCustomAttributes
import io.embrace.android.embracesdk.fixtures.maxSizeCustomEvents
import io.embrace.android.embracesdk.fixtures.maxSizeSystemAttributes
import io.embrace.android.embracesdk.fixtures.maxSizeSystemEvents
import io.embrace.android.embracesdk.fixtures.tooBigCustomAttributes
import io.embrace.android.embracesdk.fixtures.tooBigCustomEvents
import io.embrace.android.embracesdk.fixtures.tooBigSystemAttributes
import io.embrace.android.embracesdk.fixtures.tooBigSystemEvents
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.arch.datasource.SpanEvent
import io.embrace.android.embracesdk.internal.arch.datasource.SpanEventImpl
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.config.instrumented.OtelLimitsConfigImpl
import io.embrace.android.embracesdk.internal.config.instrumented.schema.OtelLimitsConfig
import io.embrace.android.embracesdk.internal.otel.config.OtelSdkConfig
import io.embrace.android.embracesdk.internal.otel.export.immediateExportDispatcher
import io.embrace.android.embracesdk.internal.otel.logs.LogSinkImpl
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkWrapper
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.id.OtelIds
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.ErrorCode
import io.opentelemetry.kotlin.tracing.SpanContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
internal class SpanServiceImplTest(
    private val otelSdkMode: OtelSdkMode,
) {
    private lateinit var spanRepository: SpanRepository
    private lateinit var dataValidator: DataValidator
    private lateinit var spansService: SpanServiceImpl
    private val clock = FakeClock()
    private val otelClock = FakeOtelKotlinClock(clock)
    private var spanCreationAllowed: Boolean = true
    private var canStartNewSpanCalls = 0
    private val telemetryService = FakeInternalTelemetryService()

    @Before
    fun setup() {
        spanRepository = SpanRepository(FakeErrorHandler())
        dataValidator = DataValidator(telemetryService = telemetryService)
        spansService = createSpanService(dataValidator)
    }

    @Test
    fun `create trace with default parameters`() {
        val embraceSpan = checkNotNull(spansService.createSpan("test-span"))
        assertNull(embraceSpan.parent)
        assertTrue(embraceSpan.start())
        assertTrue(embraceSpan.end())
        with(verifyAndReturnSoleCompletedSpan("emb-test-span")) {
            assertEquals(OtelIds.INVALID_SPAN_ID, parentSpanId)
            assertIsTypePerformance()
            assertNotPrivateSpan()
        }
    }

    @Test
    fun `create trace that is internally logged but public`() {
        val embraceSpan = checkNotNull(
            spansService.createSpan(name = "test-span", internal = true, private = false),
        )
        assertNull(embraceSpan.parent)
        assertTrue(embraceSpan.start())
        assertTrue(embraceSpan.end())
        with(verifyAndReturnSoleCompletedSpan("emb-test-span")) {
            assertNotPrivateSpan()
        }
    }

    @Test
    fun `create trace that is private but not considered internally logged`() {
        val embraceSpan = checkNotNull(
            spansService.createSpan(name = "test-span", internal = false, private = true),
        )
        assertNull(embraceSpan.parent)
        assertTrue(embraceSpan.start())
        assertTrue(embraceSpan.end())
        with(verifyAndReturnSoleCompletedSpan("test-span")) {
            assertIsPrivateSpan()
        }
    }

    @Test
    fun `create trace with custom start and end times`() {
        val embraceSpan = checkNotNull(spansService.createSpan(name = "test-span"))
        assertNull(embraceSpan.parent)
        assertTrue(embraceSpan.start(clock.now() - 1))
        assertTrue(embraceSpan.end(endTimeMs = clock.now() + 10))
        verifyAndReturnSoleCompletedSpan("emb-test-span")
    }

    @Test
    fun `create trace with custom type`() {
        val embraceSpan = checkNotNull(
            spansService.createSpan(
                name = "test-span",
                type = EmbType.Performance.Default,
            ),
        )
        assertTrue(embraceSpan.start())
        assertTrue(embraceSpan.end())
        with(verifyAndReturnSoleCompletedSpan("emb-test-span")) {
            assertEquals(OtelIds.INVALID_SPAN_ID, parentSpanId)
            assertIsTypePerformance()
        }
    }

    @Test
    fun `array attribute is recorded by content`() {
        val span = spansService.startSpan(name = "array", internal = false)
        span.setAttribute("tags", arrayOf("a", "b"))
        span.end()
        val completed = spanRepository.completedOtelSpans().single { it.name == "array" }
        assertEquals("[a, b]", completed.attributes?.single { it.key == "tags" }?.data)
    }

    @Test
    fun `create trace with children`() {
        val parentSpan = spansService.createSpan(name = "test-span")
        checkNotNull(parentSpan).start()
        val childSpan = spansService.createSpan(name = "child-span", parent = parentSpan)
        checkNotNull(childSpan).start()
        assertTrue(parentSpan.traceId == childSpan.traceId)
        assertTrue(parentSpan.spanId == checkNotNull(childSpan.parent).spanId)
        assertTrue(childSpan.end())
        assertTrue(parentSpan.end())

        val currentSpans = spanRepository.completedOtelSpans()
        assertEquals(2, currentSpans.size)
        assertTrue(currentSpans[0].traceId == currentSpans[1].traceId)

        with(currentSpans[0]) {
            assertEquals("emb-child-span", name)
            assertEquals(childSpan.spanId, spanId)
            assertEquals(childSpan.traceId, traceId)
            assertNotPrivateSpan()
        }

        with(currentSpans[1]) {
            assertEquals("emb-test-span", name)
            assertEquals(OtelIds.INVALID_SPAN_ID, parentSpanId)
            assertEquals(parentSpan.spanId, spanId)
            assertEquals(parentSpan.traceId, traceId)
            assertNotPrivateSpan()
        }
    }

    @Test
    fun `start a span with a remote parent`() {
        val span = spansService.startSpan(name = "remote-child", parent = remoteParent())
        assertTrue(span.isRecording)
        assertNull(span.parent)
        assertEquals(REMOTE_TRACE_ID, span.traceId)
        assertEquals(REMOTE_SPAN_ID, checkNotNull(span.snapshot()).parentSpanId)

        assertTrue(span.end())
        with(verifyAndReturnSoleCompletedSpan("emb-remote-child")) {
            assertEquals(REMOTE_TRACE_ID, traceId)
            assertEquals(REMOTE_SPAN_ID, parentSpanId)
        }
    }

    @Test
    fun `invalid span context parent starts a root span`() {
        val invalidParent = SpanContext.invalid.toEmbraceSpanContext()
        val span = spansService.startSpan(name = "root", parent = invalidParent)
        assertTrue(span.isRecording)
        assertNull(span.parent)
        assertTrue(span.spanContext.isValid)
        assertEquals(OtelIds.INVALID_SPAN_ID, checkNotNull(span.snapshot()).parentSpanId)

        assertTrue(spansService.recordCompletedSpan(name = "completed", startTimeMs = 10, endTimeMs = 20, parent = invalidParent))
        val completed = spanRepository.completedOtelSpans().single { it.name == "emb-completed" }
        assertEquals(OtelIds.INVALID_SPAN_ID, completed.parentSpanId)
    }

    @Test
    fun `span limits apply whatever the parent`() {
        val trackedParent = spansService.startSpan(name = "tracked-parent")
        spanCreationAllowed = false
        val parents = listOf(
            null,
            trackedParent,
            trackedParent.spanContext,
            remoteParent(),
            SpanContext.invalid.toEmbraceSpanContext(),
        )
        parents.forEach { parent ->
            assertEquals(NoopEmbraceSdkSpan, spansService.startSpan(name = "child", parent = parent))
            assertFalse(spansService.recordCompletedSpan(name = "child", startTimeMs = 10, endTimeMs = 20, parent = parent))
        }
    }

    @Test
    fun `cannot create child if parent not started`() {
        val unstartedParent = spansService.createSpan(name = "parent")
        canStartNewSpanCalls = 0
        assertEquals(NoopEmbraceSdkSpan, spansService.startSpan(name = "child", parent = unstartedParent))
        assertFalse(spansService.recordCompletedSpan(name = "child", startTimeMs = 10, endTimeMs = 20, parent = unstartedParent))
        assertEquals(0, canStartNewSpanCalls)
    }

    @Test
    fun `can create child if parent has stopped`() {
        val parentSpan = spansService.startSpan(name = "parent").apply { end() }
        val childSpan = spansService.startSpan(name = "child", parent = parentSpan)
        assertTrue(childSpan.isRecording)
        assertEquals(parentSpan, childSpan.parent)
    }

    @Test
    fun `span context of a tracked span resolves to that span`() {
        val parentSpan = spansService.startSpan(name = "parent")
        val childSpan = spansService.startSpan(name = "child", parent = parentSpan.spanContext)
        assertEquals(parentSpan, childSpan.parent)
        assertEquals(parentSpan.traceId, childSpan.traceId)

        assertTrue(spansService.recordCompletedSpan(name = "completed", startTimeMs = 10, endTimeMs = 20, parent = parentSpan.spanContext))
        val completed = spanRepository.completedOtelSpans().single { it.name == "emb-completed" }
        assertEquals(parentSpan.spanId, completed.parentSpanId)
    }

    @Test
    fun `span context in another trace is not resolved to a tracked span with the same span id`() {
        val trackedSpan = spansService.startSpan(name = "tracked")
        val parent = SpanContext.create(REMOTE_TRACE_ID, checkNotNull(trackedSpan.spanId)) {
            isRemote = true
            isSampled = true
        }.toEmbraceSpanContext()
        val childSpan = spansService.startSpan(name = "child", parent = parent)
        assertNull(childSpan.parent)
        assertEquals(REMOTE_TRACE_ID, childSpan.traceId)
        assertEquals(trackedSpan.spanId, checkNotNull(childSpan.snapshot()).parentSpanId)

        assertTrue(spansService.recordCompletedSpan(name = "completed", startTimeMs = 10, endTimeMs = 20, parent = parent))
        assertEquals(REMOTE_TRACE_ID, spanRepository.completedOtelSpans().single { it.name == "emb-completed" }.traceId)
    }

    @Test
    fun `untracked remote span context is used as the parent context without an embrace parent`() {
        val trackedSpan = spansService.startSpan(name = "tracked")
        val childSpan = spansService.startSpan(name = "child", parent = remoteParent())
        assertTrue(childSpan.isRecording)
        assertNull(childSpan.parent)
        assertEquals(REMOTE_TRACE_ID, childSpan.traceId)
        assertNotEquals(trackedSpan.traceId, childSpan.traceId)

        assertTrue(spansService.recordCompletedSpan(name = "completed", startTimeMs = 10, endTimeMs = 20, parent = remoteParent()))
        with(spanRepository.completedOtelSpans().single { it.name == "emb-completed" }) {
            assertEquals(REMOTE_TRACE_ID, traceId)
            assertEquals(REMOTE_SPAN_ID, parentSpanId)
        }
    }

    @Test
    fun `no-op span is refused as parent and as link`() {
        assertEquals(NoopEmbraceSdkSpan, spansService.startSpan(name = "child", parent = NoopEmbraceSdkSpan))
        val span = spansService.startSpan(name = "linker")
        assertFalse(span.addLink(NoopEmbraceSdkSpan))
        assertTrue(checkNotNull(span.snapshot()).links.isNullOrEmpty())
    }

    @Test
    fun `stopped span and unsampled remote context are accepted as links`() {
        val stopped = spansService.startSpan(name = "stopped").apply { end() }
        val unsampled = SpanContext.create(REMOTE_TRACE_ID, REMOTE_SPAN_ID) { isRemote = true }.toEmbraceSpanContext()
        val span = spansService.startSpan(name = "linker")
        assertTrue(span.addLink(stopped))
        assertTrue(span.addLink(unsampled))
        val links = checkNotNull(checkNotNull(span.snapshot()).links)
        assertEquals(setOf(stopped.spanId, REMOTE_SPAN_ID), links.map { it.spanId }.toSet())
    }

    @Test
    fun `child created via span context is auto-terminated with its parent`() {
        val parentSpan = spansService.startSpan(name = "parent", autoTerminationMode = AutoTerminationMode.OnBackground)
        val childSpan = spansService.startSpan(name = "child", parent = parentSpan.spanContext)
        spanRepository.autoTerminateEmbraceSpans(clock.now())
        assertFalse(parentSpan.isRecording)
        assertFalse(childSpan.isRecording)
    }

    @Test
    fun `cannot create span with if validation fails`() {
        spanCreationAllowed = false
        assertEquals(NoopEmbraceSdkSpan, spansService.createSpan(name = "test"))
    }

    @Test
    fun `cannot create or record span with blank name`() {
        listOf("", " ").forEach { name ->
            assertEquals(NoopEmbraceSdkSpan, spansService.createSpan(name = name))
            listOf(true, false).forEach { internal ->
                assertFalse(spansService.recordCompletedSpan(name = name, startTimeMs = 10, endTimeMs = 20, internal = internal))
            }
        }
        assertEquals(0, spanRepository.completedOtelSpans().size)
    }

    @Test
    fun `blank attribute key is rejected and an empty list value is kept`() {
        val span = spansService.startSpan(name = "span", internal = false)
        assertFalse(span.setAttribute(" ", "value"))
        assertTrue(span.setAttribute("empty", emptyList<String>()))
        assertTrue(span.end())
        val completed = spanRepository.completedOtelSpans().single { it.name == "span" }
        assertEquals("[]", completed.attributes?.findAttributeValue("empty"))
        assertNull(completed.attributes?.findAttributeValue(" "))
    }

    @Test
    fun `start a span directly`() {
        spanRepository.flushOtelSpans()
        val parentStartTime = clock.now()
        val parent = checkNotNull(spansService.startSpan(name = "test-span", private = false))
        val childStartTimeMs = clock.now() + 10L
        val child = checkNotNull(
            spansService.startSpan(
                name = "child-span",
                parent = parent,
                startTimeMs = childStartTimeMs,
                type = EmbType.Ux.View,
            ),
        )
        clock.tick(40L)
        val childSpanEndTimeMs = clock.now()
        assertTrue(child.end())
        with(spanRepository.flushOtelSpans().single()) {
            assertEquals("emb-child-span", name)
            assertEquals(childStartTimeMs, startTimeNanos?.nanosToMillis())
            assertEquals(childSpanEndTimeMs, endTimeNanos?.nanosToMillis())
            assertNotPrivateSpan()
            assertIsType(EmbType.Ux.View)
        }
        clock.tick(10)
        val parentEndTime = clock.now()
        assertTrue(parent.end())
        with(spanRepository.flushOtelSpans().single()) {
            assertEquals("emb-test-span", name)
            assertEquals(parentStartTime, startTimeNanos?.nanosToMillis())
            assertEquals(parentEndTime, endTimeNanos?.nanosToMillis())
            assertNotPrivateSpan()
        }
    }

    @Test
    fun `record internal but public completed span with all the fixings`() {
        val expectedName = "test-span"
        val expectedStartTimeMs = clock.now()
        val expectedEndTimeMs = expectedStartTimeMs + 100L
        val expectedType = EmbType.Performance.Default
        val expectedAttributes = mapOf(
            Pair("attribute1", "value1"),
            Pair("attribute2", "value2"),
        )
        val expectedEvents = listOf(
            SpanEventImpl(name = "event1", timestampNanos = 1_000_000L, attributes = expectedAttributes),
            SpanEventImpl(name = "event2", timestampNanos = 5_000_000L, attributes = expectedAttributes),
        )

        spansService.recordCompletedSpan(
            name = expectedName,
            startTimeMs = expectedStartTimeMs,
            endTimeMs = expectedEndTimeMs,
            type = expectedType,
            private = false,
            attributes = expectedAttributes,
            events = expectedEvents,
        )

        with(verifyAndReturnSoleCompletedSpan("emb-$expectedName")) {
            assertEquals(expectedStartTimeMs, startTimeNanos?.nanosToMillis())
            assertEquals(expectedEndTimeMs, endTimeNanos?.nanosToMillis())
            assertIsTypePerformance()
            assertEquals(OtelIds.INVALID_SPAN_ID, parentSpanId)
            assertNotPrivateSpan()
            expectedAttributes.forEach {
                assertEquals(it.value, attributes?.findAttributeValue(it.key))
            }
            assertEquals(expectedEvents.map { it.toEmbracePayload() }, events)
        }
    }

    @Test
    fun `record completed child span`() {
        val expectedName = "child-span"
        val expectedStartTimeMs = clock.now()
        val expectedEndTimeMs = expectedStartTimeMs + 100L
        val parentSpan = checkNotNull(spansService.createSpan(name = "test-span"))
        assertTrue(parentSpan.start())
        assertTrue(
            spansService.recordCompletedSpan(
                name = expectedName,
                startTimeMs = expectedStartTimeMs,
                endTimeMs = expectedEndTimeMs,
                parent = parentSpan,
            ),
        )

        with(verifyAndReturnSoleCompletedSpan("emb-$expectedName")) {
            assertEquals(expectedStartTimeMs, startTimeNanos?.nanosToMillis())
            assertEquals(expectedEndTimeMs, endTimeNanos?.nanosToMillis())
            assertNotPrivateSpan()
        }
        assertTrue(parentSpan.end())

        val currentSpans = spanRepository.completedOtelSpans()
        assertEquals(2, currentSpans.size)
        assertTrue(currentSpans[0].traceId == currentSpans[1].traceId)
        assertTrue(currentSpans[0].parentSpanId == currentSpans[1].spanId)
    }

    @Test
    fun `record spans with different ending error codes `() {
        ErrorCode.entries.forEach { errorCode ->
            assertTrue(
                spansService.recordCompletedSpan(
                    name = "test${errorCode.name}",
                    startTimeMs = clock.now(),
                    endTimeMs = clock.now() + 1,
                    errorCode = errorCode.toErrorCodeAttribute(),
                ),
            )
            with(verifyAndReturnSoleCompletedSpan("emb-test${errorCode.name}")) {
                assertError(errorCode)
            }
            spanRepository.flushOtelSpans()
        }
    }

    @Test
    fun `validate start and end times for a completed span`() {
        assertFalse(
            spansService.recordCompletedSpan(
                name = "test-pan",
                startTimeMs = 500,
                endTimeMs = 499,
            ),
        )
    }

    @Test
    fun `nanosecond timestamps for a completed span are normalized to millis`() {
        val expectedStartTimeMs = clock.now()
        val expectedEndTimeMs = expectedStartTimeMs + 100L

        assertTrue(
            spansService.recordCompletedSpan(
                name = "test-span",
                startTimeMs = expectedStartTimeMs.millisToNanos(),
                endTimeMs = expectedEndTimeMs.millisToNanos(),
            ),
        )

        with(verifyAndReturnSoleCompletedSpan("emb-test-span")) {
            assertEquals(expectedStartTimeMs, startTimeNanos?.nanosToMillis())
            assertEquals(expectedEndTimeMs, endTimeNanos?.nanosToMillis())
        }
    }

    @Test
    fun `completed span timestamps are normalized before start and end times are validated`() {
        val expectedStartTimeMs = clock.now()
        val expectedEndTimeMs = expectedStartTimeMs + 100L

        // mixed units: the raw values compare as start > end, but the normalized ones do not
        assertTrue(
            spansService.recordCompletedSpan(
                name = "test-span",
                startTimeMs = expectedStartTimeMs.millisToNanos(),
                endTimeMs = expectedEndTimeMs,
            ),
        )

        with(verifyAndReturnSoleCompletedSpan("emb-test-span")) {
            assertEquals(expectedStartTimeMs, startTimeNanos?.nanosToMillis())
            assertEquals(expectedEndTimeMs, endTimeNanos?.nanosToMillis())
        }
    }

    @Test
    fun `validate normalized start and end times for a completed span`() {
        assertFalse(
            spansService.recordCompletedSpan(
                name = "test-span",
                startTimeMs = (clock.now() + 100L).millisToNanos(),
                endTimeMs = clock.now().millisToNanos(),
            ),
        )
    }

    @Test
    fun `record lambda running as an internal but public trace`() {
        val returnThis = "yooooo"
        val lambdaReturn = spansService.recordSpan(name = "test-span", private = false) {
            returnThis
        }

        assertEquals(returnThis, lambdaReturn)
        with(verifyAndReturnSoleCompletedSpan("emb-test-span")) {
            assertEquals(OtelIds.INVALID_SPAN_ID, parentSpanId)
            assertIsTypePerformance()
            assertNotPrivateSpan()
        }
    }

    @Test
    fun `record lambda running as a child span`() {
        val parentSpan = checkNotNull(spansService.createSpan(name = "test-span"))
        assertTrue(parentSpan.start())
        spansService.recordSpan(name = "child-span", parent = parentSpan) {
            parentSpan.hashCode()
        }

        assertTrue(parentSpan.end())

        val currentSpans = spanRepository.completedOtelSpans()
        assertEquals(2, currentSpans.size)
        assertTrue(currentSpans[0].traceId == currentSpans[1].traceId)
        assertTrue(currentSpans[0].parentSpanId == currentSpans[1].spanId)

        with(currentSpans[0]) {
            assertEquals("emb-child-span", name)
            assertNotPrivateSpan()
        }
    }

    @Test
    fun `recording span as lambda throws an exception will record a failed span and rethrows exception`() {
        assertThrows(RuntimeException::class.java) {
            spansService.recordSpan(name = "test-span") {
                throw RuntimeException("You done bad")
            }
        }

        with(verifyAndReturnSoleCompletedSpan("emb-test-span")) {
            assertError(ErrorCode.Failure)
        }
    }

    @Test
    fun `recording span as lambda when span cannot be recorded will run code but not log span`() {
        spanCreationAllowed = false
        var executed = false
        spansService.recordSpan(name = "test-span") {
            executed = true
        }

        assertTrue(executed)
        assertEquals(0, spanRepository.completedOtelSpans().size)
    }

    @Test
    fun `check name length limit for non-internal spans`() {
        assertNotNull(spansService.createSpan(name = TOO_LONG_SPAN_NAME, internal = false))
        assertTrue(
            spansService.recordCompletedSpan(
                name = TOO_LONG_SPAN_NAME,
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = false,
            ),
        )
        assertNotNull(spansService.recordSpan(name = TOO_LONG_SPAN_NAME, internal = false) { 1 })
        assertEquals(2, spanRepository.completedOtelSpans().size)
        assertNotNull(spansService.createSpan(name = MAX_LENGTH_SPAN_NAME, internal = false))
        assertNotNull(spansService.recordSpan(name = MAX_LENGTH_SPAN_NAME, internal = false) { 2 })
        assertTrue(
            spansService.recordCompletedSpan(
                name = MAX_LENGTH_SPAN_NAME,
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = false,
            ),
        )
        assertEquals(4, spanRepository.completedOtelSpans().size)
    }

    @Test
    fun `check limits for internal spans`() {
        assertNotNull(spansService.createSpan(name = TOO_LONG_INTERNAL_SPAN_NAME, internal = true))
        assertTrue(
            spansService.recordCompletedSpan(
                name = TOO_LONG_INTERNAL_SPAN_NAME,
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = true,
            ),
        )
        assertTrue(
            spansService.recordCompletedSpan(
                name = MAX_LENGTH_INTERNAL_SPAN_NAME,
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = true,
                attributes = tooBigSystemAttributes,
            ),
        )
        assertTrue(
            spansService.recordCompletedSpan(
                name = MAX_LENGTH_INTERNAL_SPAN_NAME,
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = true,
                events = tooBigSystemEvents,
            ),
        )
        assertNotNull(
            spansService.recordSpan(name = TOO_LONG_INTERNAL_SPAN_NAME, internal = true) {
                1
            },
        )
        assertNotNull(spansService.createSpan(name = MAX_LENGTH_INTERNAL_SPAN_NAME, internal = true))
        assertNotNull(
            spansService.recordSpan(name = MAX_LENGTH_INTERNAL_SPAN_NAME, internal = true) {
                2
            },
        )
        assertTrue(
            spansService.recordCompletedSpan(
                name = MAX_LENGTH_INTERNAL_SPAN_NAME,
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = true,
                attributes = maxSizeSystemAttributes,
                events = maxSizeSystemEvents,
            ),
        )
        val completedSpans = spanRepository.completedOtelSpans()
        assertEquals(6, completedSpans.size)
        assertEquals(2, completedSpans.filter { it.name?.endsWith("...") == true }.size)
    }

    @Test
    fun `completed spans keep their first 100 attributes and 10 events, and internal ones drop all past 100 attributes`() {
        val customEvents = (0 until 11).map { SpanEventImpl("event$it", 100L, emptyMap()) }
        assertTrue(
            spansService.recordCompletedSpan(
                name = "custom",
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = false,
                attributes = (0 until 101).associate { "key$it" to "value" },
                events = customEvents,
            ),
        )
        assertEquals(
            listOf("span_event" to AppliedLimitType.Drop, "span_attribute" to AppliedLimitType.TruncateAttributes),
            telemetryService.appliedLimits,
        )
        telemetryService.appliedLimits.clear()
        assertTrue(
            spansService.recordCompletedSpan(
                name = "internal",
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = true,
                attributes = (0 until 301).associate { "key$it" to "value" },
            ),
        )
        assertEquals(
            listOf("span_attribute" to AppliedLimitType.TruncateAttributes) + List(200) {
                "span_attribute" to AppliedLimitType.Drop
            },
            telemetryService.appliedLimits,
        )

        val spans = spanRepository.completedOtelSpans()
        val custom = spans.single { it.name == "custom" }
        assertEquals((0 until 100).map { "key$it" }.toSet(), custom.customAttributeKeys())
        assertEquals((0 until 10).map { "event$it" }, custom.events?.map { it.name })
        assertEquals(100, spans.single { it.name == "emb-internal" }.customAttributeKeys().size)
    }

    @Test
    fun `a span at its system and custom attribute caps drops custom attributes to keep the total under 400, tracked`() {
        val span = checkNotNull(spansService.createSpan(name = "full", internal = false))
        assertTrue(span.start())
        repeat(300 - span.attributes().size) { span.addSystemAttribute("system$it", "value") }
        repeat(100) { assertTrue(span.setAttribute("key$it", "value")) }
        assertEquals(400, span.attributes().size)
        assertTrue(span.end())

        // room is left for the 4 attributes the span processor may add; this one adds 3 (the process identifier and both
        // session ids), so the exported total is 399
        val exported = checkNotNull(spanRepository.completedOtelSpans().single().attributes).mapNotNull { it.key }.toSet()
        assertEquals(399, exported.size)
        assertEquals(4, span.attributes().keys.count { it !in exported })
        assertTrue(span.attributes().keys.filter { it !in exported }.all { it.startsWith("key") })
        assertEquals(3, exported.count { it !in span.attributes() })
        assertEquals(List(4) { "span_attribute" to AppliedLimitType.Drop }, telemetryService.appliedLimits)
    }

    @Test
    fun `a span at its caps ended with an error code drops one more custom attribute to keep the total under 400, tracked`() {
        val span = checkNotNull(spansService.createSpan(name = "full", internal = false))
        assertTrue(span.start())
        repeat(300 - span.attributes().size) { span.addSystemAttribute("system$it", "value") }
        repeat(100) { assertTrue(span.setAttribute("key$it", "value")) }
        assertTrue(span.end(ErrorCode.Failure))

        // room is left for the 4 attributes the span processor may add and the error code, so 95 of the app's go
        val exported = checkNotNull(spanRepository.completedOtelSpans().single().attributes).mapNotNull { it.key }.toSet()
        assertEquals(300, span.attributes().keys.count { it in exported && !it.startsWith("key") })
        assertEquals(95, exported.count { it.startsWith("key") })
        assertTrue(exported.size <= 400)
        assertEquals(List(5) { "span_attribute" to AppliedLimitType.Drop }, telemetryService.appliedLimits)
    }

    @Test
    fun `attributes a span was created with take their room before those set later`() {
        val span = spansService.startSpan(
            name = "full",
            internal = false,
            startAction = { repeat(10) { setAttribute("start$it", "value") } },
        )
        repeat(300 - (span.attributes().size - 10)) { span.addSystemAttribute("system$it", "value") }
        repeat(90) { assertTrue(span.setAttribute("key$it", "value")) }
        assertTrue(span.end())

        // 4 attributes of the span processor and the 10 the span was created with leave room for 86 set later
        val exported = checkNotNull(spanRepository.completedOtelSpans().single().attributes).mapNotNull { it.key }.toSet()
        assertEquals(10, exported.count { it.startsWith("start") })
        assertEquals(86, exported.count { it.startsWith("key") })
        assertEquals(List(4) { "span_attribute" to AppliedLimitType.Drop }, telemetryService.appliedLimits)
    }

    @Test
    fun `where the room under OpenTelemetry's limit cannot be read, a span keeps only the attributes it was created with`() {
        var failing = false
        val limits = object : OtelLimitsConfig by OtelLimitsConfigImpl {
            override fun getMaxSystemAttributeCount(): Int =
                if (failing) error("system count") else OtelLimitsConfigImpl.getMaxSystemAttributeCount()
        }
        val spanErrorHandler = FakeErrorHandler(throwOnSdkError = false)
        spansService = createSpanService(
            DataValidator(otelLimitsConfig = limits, telemetryService = telemetryService),
            spanErrorHandler,
        )
        val span = spansService.startSpan(
            name = "unreadable",
            internal = false,
            startAction = { repeat(10) { setAttribute("start$it", "value") } },
        )
        repeat(5) { assertTrue(span.setAttribute("key$it", "value")) }
        failing = true
        assertTrue(span.end())

        val exported = checkNotNull(spanRepository.completedOtelSpans().single().attributes).mapNotNull { it.key }.toSet()
        assertEquals(10, exported.count { it.startsWith("start") })
        assertEquals(0, exported.count { it.startsWith("key") })
        assertEquals(List(5) { "span_attribute" to AppliedLimitType.Drop }, telemetryService.appliedLimits)
        assertEquals(listOf("SpanOperationFail"), spanErrorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `check events limit`() {
        val maxEventAttrCount = dataValidator.otelLimitsConfig.getMaxEventAttributeCount()
        assertTrue(
            spansService.recordCompletedSpan(
                name = "too many events",
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = false,
                events = tooBigCustomEvents,
            ),
        )
        assertTrue(
            spansService.recordCompletedSpan(
                name = MAX_LENGTH_SPAN_NAME,
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = false,
                events = maxSizeCustomEvents,
            ),
        )

        assertEquals(maxEventAttrCount, spanRepository.flushOtelSpans().single { it.name == "too many events" }.events?.size)

        val attributesMap = mutableMapOf(
            Pair(TOO_LONG_ATTRIBUTE_KEY, "value"),
            Pair("key", TOO_LONG_ATTRIBUTE_VALUE),
        )
        repeat(8) {
            attributesMap["key$it"] = "value"
        }

        val events = mutableListOf<SpanEvent>(SpanEventImpl("event", 100L, attributesMap))
        repeat(dataValidator.otelLimitsConfig.getMaxCustomEventCount() - 1) {
            events.add(SpanEventImpl("event", 100L, emptyMap()))
        }
        assertTrue(
            spansService.recordCompletedSpan(
                name = MAX_LENGTH_SPAN_NAME,
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = false,
                events = events,
            ),
        )

        val completedSpans = spanRepository.completedOtelSpans()
        assertEquals(1, completedSpans.size)
        assertEquals(10, completedSpans[0].events?.size)
        assertEquals(maxEventAttrCount, completedSpans[0].events?.get(0)?.attributes?.size)
    }

    @Test
    fun `check attributes limit`() {
        assertTrue(
            spansService.recordCompletedSpan(
                name = "too many attributes",
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = false,
                attributes = tooBigCustomAttributes,
            ),
        )
        assertTrue(
            spansService.recordCompletedSpan(
                name = MAX_LENGTH_SPAN_NAME,
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = false,
                attributes = maxSizeCustomAttributes,
            ),
        )

        spanRepository.flushOtelSpans()

        val maxCustomAttrCount = dataValidator.otelLimitsConfig.getMaxCustomAttributeCount()
        val attributesMap = mutableMapOf(
            Pair(TOO_LONG_ATTRIBUTE_KEY, "value"),
            Pair("ssskey", TOO_LONG_ATTRIBUTE_VALUE),
        )
        repeat(maxCustomAttrCount) {
            attributesMap["test-key$it"] = "value"
        }

        assertTrue(
            spansService.recordCompletedSpan(
                name = MAX_LENGTH_SPAN_NAME,
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = false,
                attributes = attributesMap,
            ),
        )

        val truncatedAttributesSpan = spanRepository.completedOtelSpans().single { it.name == MAX_LENGTH_SPAN_NAME }
        val attrs = checkNotNull(truncatedAttributesSpan.attributes)
        val truncatedAttrCount = attrs.filter { it.key?.startsWith("sss") == true }.size
        assertEquals(2, truncatedAttrCount)
        assertEquals(98, attrs.filter { it.key?.startsWith("test-key") == true }.size)
    }

    @Test
    fun `bypass validation for non-internal spans`() {
        spansService = createSpanService(
            DataValidator(
                bypassValidation = { true },
                telemetryService = FakeInternalTelemetryService(),
            ),
        )

        assertNotNull(spansService.createSpan(name = TOO_LONG_SPAN_NAME, internal = false))
        assertTrue(
            spansService.recordCompletedSpan(
                name = TOO_LONG_SPAN_NAME,
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = false,
            ),
        )
        assertTrue(
            spansService.recordCompletedSpan(
                name = "too many events",
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = false,
                events = tooBigCustomEvents,
            ),
        )
        assertTrue(
            spansService.recordCompletedSpan(
                name = "too many attributes",
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = false,
                attributes = tooBigCustomAttributes,
            ),
        )
    }

    @Test
    fun `without an app ID internal spans take no Embrace limits either`() {
        spansService = createSpanService(
            DataValidator(
                bypassValidation = { true },
                telemetryService = FakeInternalTelemetryService(),
            ),
        )

        assertNotNull(spansService.createSpan(name = TOO_LONG_INTERNAL_SPAN_NAME, internal = true))
        assertTrue(
            spansService.recordCompletedSpan(
                name = TOO_LONG_INTERNAL_SPAN_NAME,
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = true,
            ),
        )
        assertTrue(
            spansService.recordCompletedSpan(
                name = "too many events",
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = true,
                events = tooBigSystemEvents,
            ),
        )
        assertTrue(
            spansService.recordCompletedSpan(
                name = "too many attributes",
                startTimeMs = 100L,
                endTimeMs = 200L,
                internal = true,
                attributes = tooBigSystemAttributes,
            ),
        )

        assertEquals(3, spanRepository.completedOtelSpans().size)
        assertTrue(spanRepository.completedOtelSpans().any { it.name?.endsWith(TOO_LONG_INTERNAL_SPAN_NAME) == true })
    }

    @Test
    fun `service works on construction`() {
        assertNotEquals(NoopEmbraceSdkSpan, spansService.createSpan("test-span"))
        assertNotEquals(NoopEmbraceSdkSpan, spansService.startSpan("test-span"))
        assertTrue(spansService.recordCompletedSpan("test-span", 10, 20))
        var lambdaRan = false
        spansService.recordSpan("test-span") { lambdaRan = true }
        assertTrue(lambdaRan)
        assertEquals(2, spanRepository.completedOtelSpans().size)
    }

    private fun createSpanService(
        dataValidator: DataValidator = this.dataValidator,
        spanErrorHandler: FakeErrorHandler = FakeErrorHandler(),
    ): SpanServiceImpl {
        val otelSdkConfig = OtelSdkConfig(
            spanRepository = spanRepository,
            logSink = LogSinkImpl(FakeErrorHandler()),
            sdkName = "test-sdk",
            sdkVersion = "1.0",
            appVersion = "1.0.0",
            packageName = "com.test.app",
            systemInfo = SystemInfo(),
            uuidSource = TestUuidSource(),
            errorHandler = FakeErrorHandler(),
            sessionIdsProvider = { FakeSessionIdsProvider(userSessionId = "fake-session-id") },
            processIdentifierProvider = { "fake-pid" },
            externalExportDispatcher = immediateExportDispatcher(),
            telemetryService = FakeInternalTelemetryService(),
            bypassLimits = { false },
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
            telemetryService = telemetryService,
            errorHandler = spanErrorHandler,
        )

        return SpanServiceImpl(
            spanRepository = spanRepository,
            dataValidator = dataValidator,
            canStartNewSpan = ::canStartNewSpan,
            embraceSpanFactory = embraceSpanFactory,
            tracer = otelSdkWrapper.sdkTracer,
            openTelemetry = otelSdkWrapper.openTelemetryKotlin,
        )
    }

    private fun Span.customAttributeKeys(): Set<String> =
        checkNotNull(attributes).mapNotNull { it.key }.filterNot { it.startsWith("emb.") }.toSet()

    private fun remoteParent() = SpanContext.create(REMOTE_TRACE_ID, REMOTE_SPAN_ID) {
        isRemote = true
        isSampled = true
    }.toEmbraceSpanContext()

    private fun verifyAndReturnSoleCompletedSpan(name: String): Span {
        val currentSpans = spanRepository.completedOtelSpans()
        assertEquals(1, currentSpans.size)
        assertEquals(name, currentSpans[0].name)
        return currentSpans[0]
    }

    @Suppress("UNUSED_PARAMETER")
    private fun canStartNewSpan(internal: Boolean, type: EmbType): Boolean {
        canStartNewSpanCalls++
        return spanCreationAllowed
    }

    companion object {
        private const val REMOTE_TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
        private const val REMOTE_SPAN_ID = "b7ad6b7169203331"

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
