package io.embrace.android.embracesdk.internal.arch.destination

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.assertNonSystemStateValue
import io.embrace.android.embracesdk.assertions.assertSystemStateValue
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeClock.Companion.DEFAULT_FAKE_CURRENT_TIME
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeLogRecord
import io.embrace.android.embracesdk.fakes.FakeOpenTelemetryLogger
import io.embrace.android.embracesdk.fakes.FakeSpanService
import io.embrace.android.embracesdk.fakes.TestState
import io.embrace.android.embracesdk.fakes.TestStateValue
import io.embrace.android.embracesdk.fakes.getTraceIdFromTraceparent
import io.embrace.android.embracesdk.internal.arch.attrs.asPair
import io.embrace.android.embracesdk.internal.arch.datasource.LogProcess
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.SpanEventImpl
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.Log
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.logs.SdkLogMark
import io.embrace.android.embracesdk.internal.otel.sdk.hasEmbraceAttribute
import io.embrace.android.embracesdk.internal.otel.toEmbracePayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateStamp
import io.embrace.android.embracesdk.semconv.EmbStateTransitionAttributes
import io.opentelemetry.kotlin.context.currentContext
import io.opentelemetry.kotlin.tracing.StatusCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class TelemetryDestinationImplTest {
    private lateinit var impl: TelemetryDestination
    private lateinit var clock: FakeClock
    private lateinit var spanService: FakeSpanService
    private lateinit var logger: FakeOpenTelemetryLogger
    private lateinit var currentSessionPartSpan: FakeCurrentSessionPartSpan
    private var sessionDataUpdated = false

    @Before
    fun setup() {
        clock = FakeClock()
        spanService = FakeSpanService()
        logger = FakeOpenTelemetryLogger()
        currentSessionPartSpan = FakeCurrentSessionPartSpan()
        impl = createDestination()
    }

    private fun createDestination(): TelemetryDestination =
        TelemetryDestinationImpl(
            clock = clock,
            spanService = spanService,
            loggerSupplier = { logger },
            currentSessionPartSpan = currentSessionPartSpan,
        ).also {
            it.sessionUpdateAction = { sessionDataUpdated = true }
        }

    @Test
    fun `check expected values added to every OTel log`() {
        impl = createDestination()
        val expectedSchemaType = Log(
            TelemetryAttributes(
                customAttributes = mapOf("foo" to "bar"),
            ),
        )
        impl.addLog(
            schemaType = expectedSchemaType,
            severity = LogSeverity.ERROR,
            message = "test",
        )
        logger.logs.single().assertFakeEvent(
            expectedTimestamp = clock.now().millisToNanos(),
            expectedMessage = "test",
            expectedSeverity = Severity.ERROR,
            expectedSchemaType = expectedSchemaType,
            expectedIsPrivate = false,
        )
        verifyAndResetSessionUpdate()
    }

    @Test
    fun `typed log attributes are emitted as their payload string`() {
        impl = createDestination()
        impl.addLog(
            schemaType = Log(
                TelemetryAttributes(
                    customAttributes = mapOf("long" to 5L, "list" to listOf("a", "b"), "bytes" to byteArrayOf(1, 2)),
                ),
            ),
            severity = LogSeverity.INFO,
            message = "test",
        )
        val attributes = logger.logs.single().attributes
        assertEquals("5", attributes["long"])
        assertEquals("[a, b]", attributes["list"])
        assertEquals("[1, 2]", attributes["bytes"])
    }

    private fun FakeLogRecord.assertFakeEvent(
        expectedTimestamp: Long,
        expectedMessage: String?,
        expectedSeverity: Severity,
        expectedSchemaType: SchemaType,
        expectedIsPrivate: Boolean,
    ) {
        assertEquals(expectedTimestamp, timestamp)
        assertEquals(expectedMessage, body)
        assertEquals(expectedSeverity.name, severityNumber?.name)
        assertAttributes(
            expectedSchemaType = expectedSchemaType,
            expectedAdditionalAttributes = if (expectedIsPrivate) {
                mapOf(PrivateSpan.asPair())
            } else {
                emptyMap()
            },
        )
    }

    private fun FakeLogRecord.assertAttributes(
        expectedSchemaType: SchemaType,
        expectedAdditionalAttributes: Map<String, String>,
    ) {
        val logAttributes = attributes.mapValues { it.value.toString() }
        (expectedSchemaType.attributes() + expectedAdditionalAttributes).forEach { attr ->
            assertEquals(attr.value, logAttributes[attr.key])
        }
        assertTrue(logAttributes.hasEmbraceAttribute(expectedSchemaType.telemetryType))
    }

    @Test
    fun `check that private value is set`() {
        val expectedSchemaType = Log(TelemetryAttributes())
        impl.addLog(
            schemaType = expectedSchemaType,
            severity = LogSeverity.ERROR,
            message = "test",
            isPrivate = true,
        )
        logger.logs.single().assertFakeEvent(
            expectedTimestamp = clock.now().millisToNanos(),
            expectedMessage = "test",
            expectedSeverity = Severity.ERROR,
            expectedSchemaType = expectedSchemaType,
            expectedIsPrivate = true,
        )

        impl.addLog(
            schemaType = expectedSchemaType,
            severity = LogSeverity.ERROR,
            message = "test",
            isPrivate = false,
        )
        logger.logs.last().assertFakeEvent(
            expectedTimestamp = clock.now().millisToNanos(),
            expectedMessage = "test",
            expectedSeverity = Severity.ERROR,
            expectedSchemaType = expectedSchemaType,
            expectedIsPrivate = false,
        )
    }

    @Test
    fun `timestamp can be overridden`() {
        val expectedSchemaType = Log(TelemetryAttributes())
        val fakeTimeMs = DEFAULT_FAKE_CURRENT_TIME
        impl.addLog(
            schemaType = Log(TelemetryAttributes()),
            severity = LogSeverity.ERROR,
            message = "test",
            timestampMs = fakeTimeMs,
        )

        logger.logs.single().assertFakeEvent(
            expectedTimestamp = fakeTimeMs.millisToNanos(),
            expectedMessage = "test",
            expectedSeverity = Severity.ERROR,
            expectedSchemaType = expectedSchemaType,
            expectedIsPrivate = false,
        )
    }

    @Test
    fun `state capture records the value type only for system values`() {
        val initialValue = TestStateValue.SystemValue("init")
        val nonSystemValue = TestStateValue.NonSystemValue("foo")
        val systemValue = TestStateValue.SystemValue("sys")
        val dupeNameValue = TestStateValue.NonSystemValue("sys")
        val token = impl.startSessionPartStateCapture(TestState(initialValue))
        val span = spanService.createdSpans.single()
        span.attributes.assertSystemStateValue(initialValue, EmbStateTransitionAttributes.EMB_STATE_INITIAL_VALUE)

        token.update(newValue = nonSystemValue, transitionTimeMs = clock.tick())
        token.update(newValue = dupeNameValue, transitionTimeMs = clock.tick())
        token.update(newValue = systemValue, transitionTimeMs = clock.tick())
        token.update(
            newValue = dupeNameValue,
            transitionTimeMs = clock.tick(),
            transitionAttributes = mapOf(EmbStateTransitionAttributes.EMB_STATE_VALUE_TYPE to "spoofed"),
        )

        val events = span.events.toList()
        assertEquals(4, events.size)
        events[0].attributes.assertNonSystemStateValue(nonSystemValue, EmbStateTransitionAttributes.EMB_STATE_NEW_VALUE)
        events[1].attributes.assertNonSystemStateValue(dupeNameValue, EmbStateTransitionAttributes.EMB_STATE_NEW_VALUE)
        events[2].attributes.assertSystemStateValue(systemValue, EmbStateTransitionAttributes.EMB_STATE_NEW_VALUE)
        events[3].attributes.assertNonSystemStateValue(dupeNameValue, EmbStateTransitionAttributes.EMB_STATE_NEW_VALUE)
    }

    @Test
    fun `test start span capture`() {
        val span = impl.startSpanCapture(SchemaType.Breadcrumb("Whoops"), 5)
        assertNotNull(span)
        verifyAndResetSessionUpdate()
        span.stop()
        verifyAndResetSessionUpdate()
    }

    @Test
    fun `span started without a parent is a root span`() {
        impl.startSpanCapture(
            schemaType = SchemaType.NetworkRequest(emptyMap()),
            startTimeMs = 5,
        )

        assertNull(spanService.createdSpans.single().parent)
    }

    @Test
    fun `span started with a resolvable parent shares the same trace id with that parent`() {
        val parentSpan = FakeEmbraceSdkSpan.started()
        val parentSpanId = checkNotNull(parentSpan.spanId)
        spanService.addKnownSpan(parentSpan)

        val token = impl.startSpanCapture(
            schemaType = SchemaType.NetworkRequest(emptyMap()),
            startTimeMs = 5,
            parentSpanId = parentSpanId,
        )

        val childTraceId = checkNotNull(token.asW3cTraceparent()).getTraceIdFromTraceparent()
        assertEquals(parentSpan.traceId, childTraceId)
    }

    @Test
    fun `span started without a parent that can be resolved has no parent`() {
        val parentSpan = FakeEmbraceSdkSpan.started()
        val parentSpanId = checkNotNull(parentSpan.spanId)

        impl.startSpanCapture(
            schemaType = SchemaType.NetworkRequest(emptyMap()),
            startTimeMs = 5,
            parentSpanId = parentSpanId,
        )

        assertNull(spanService.createdSpans.single().parent)
    }

    @Test
    fun `span started with an unknown parent and its trace id has a remote parent`() {
        impl.startSpanCapture(
            schemaType = SchemaType.NetworkRequest(emptyMap()),
            startTimeMs = 5,
            parentSpanId = REMOTE_SPAN_ID,
            parentTraceId = REMOTE_TRACE_ID,
        )

        val span = spanService.createdSpans.single()
        assertNull(span.parent)
        with(span.parentContext.span.spanContext) {
            assertEquals(REMOTE_TRACE_ID, traceId)
            assertEquals(REMOTE_SPAN_ID, spanId)
            assertTrue(isRemote)
            assertTrue(traceFlags.isSampled)
        }
    }

    @Test
    fun `known parent with a different trace id is used as a remote parent`() {
        val parentSpan = FakeEmbraceSdkSpan.started()
        spanService.addKnownSpan(parentSpan)
        val parentSpanId = checkNotNull(parentSpan.spanId)

        impl.startSpanCapture(
            schemaType = SchemaType.NetworkRequest(emptyMap()),
            startTimeMs = 5,
            parentSpanId = parentSpanId,
            parentTraceId = REMOTE_TRACE_ID,
        )

        val span = spanService.createdSpans.single()
        assertNull(span.parent)
        assertEquals(REMOTE_TRACE_ID, span.parentContext.span.spanContext.traceId)
    }

    @Test
    fun `known parent with a matching trace id is used as the embrace parent`() {
        val parentSpan = FakeEmbraceSdkSpan.started()
        spanService.addKnownSpan(parentSpan)

        impl.startSpanCapture(
            schemaType = SchemaType.NetworkRequest(emptyMap()),
            startTimeMs = 5,
            parentSpanId = checkNotNull(parentSpan.spanId),
            parentTraceId = checkNotNull(parentSpan.traceId),
        )

        assertEquals(parentSpan, spanService.createdSpans.single().parent)
    }

    @Test
    fun `invalid remote parent ids start a root span`() {
        impl.startSpanCapture(
            schemaType = SchemaType.NetworkRequest(emptyMap()),
            startTimeMs = 5,
            parentSpanId = REMOTE_SPAN_ID,
            parentTraceId = "00000000000000000000000000000000",
        )

        val span = spanService.createdSpans.single()
        assertNull(span.parent)
        assertFalse(span.parentContext.span.spanContext.isValid)
    }

    @Test
    fun `test record successful span`() {
        val name = "success-span"
        val clock = FakeClock()
        val startTimeMs = clock.now()
        clock.tick(10)
        val endTimeMs = clock.now()
        impl.recordCompletedSpan(
            name,
            startTimeMs,
            endTimeMs,
            attributes = mapOf("foo" to "bar"),
            events = listOf(SpanEventImpl("event", clock.now().millisToNanos(), mapOf("key" to "value"))),
        )
        val span = spanService.createdSpans.single()
        assertEquals(name, span.name)
        assertEquals(startTimeMs, span.spanStartTimeMs)
        assertEquals(endTimeMs, span.spanEndTimeMs)
        assertEquals(StatusCode.UNSET, span.status.statusCode)
        assertTrue(span.hasEmbraceAttribute(EmbType.Performance.Default))
        assertFalse(span.attributes.containsKey(ErrorCodeAttribute.Failure.key))
        assertEquals("bar", span.attributes["foo"])
        val event = span.events.single()
        assertEquals("event", event.name)
        assertEquals(clock.now().millisToNanos(), event.timestampNanos)
        assertEquals("value", event.attributes["key"])
        assertNull(span.parent)
        verifyAndResetSessionUpdate()
    }

    @Test
    fun `test record failed span with attributes`() {
        val name = "failed-span"
        val startTimeMs = 5L
        val endTimeMs = 15L
        val errorCode = ErrorCodeAttribute.Failure
        val type = EmbType.Performance.Network
        val attributes = mapOf("foo" to "bar")
        impl.recordCompletedSpan(
            name = name,
            startTimeMs = startTimeMs,
            endTimeMs = endTimeMs,
            errorCode = errorCode,
            parent = null,
            type = type,
            internal = true,
            private = false,
            attributes = attributes,
        )
        val span = spanService.createdSpans.single()
        assertEquals(name, span.name)
        assertEquals(startTimeMs, span.spanStartTimeMs)
        assertEquals(endTimeMs, span.spanEndTimeMs)
        assertEquals(Span.Status.ERROR, span.status.statusCode.toEmbracePayload())
        assertTrue(span.hasEmbraceAttribute(type))
        assertTrue(span.hasEmbraceAttribute(errorCode))
        assertEquals(type, span.type)
        assertEquals(attributes + mapOf(type.asPair(), errorCode.asPair()), span.attributes)
        verifyAndResetSessionUpdate()
    }

    @Test
    fun `test start simple span`() {
        val name = "success-span"
        val startTimeMs = clock.now()
        val token = impl.startSpanCapture(
            name,
            startTimeMs,
        )
        token.stop()

        val span = spanService.createdSpans.single()
        assertEquals(name, span.name)
        assertEquals(startTimeMs, span.spanStartTimeMs)
        assertEquals(StatusCode.UNSET, span.status.statusCode)
        assertTrue(span.hasEmbraceAttribute(EmbType.Performance.Default))
        assertFalse(span.attributes.containsKey(ErrorCodeAttribute.Failure.key))
        assertNull(span.parent)
        verifyAndResetSessionUpdate()
    }

    @Test
    fun `test session part span events`() {
        currentSessionPartSpan.readySession()
        val current = checkNotNull(currentSessionPartSpan.current())
        val schemaType = SchemaType.Breadcrumb("Hi")
        impl.addSessionPartEvent(schemaType, 5)
        verifyAndResetSessionUpdate()

        val event = (current as FakeEmbraceSdkSpan).events.single()
        assertEquals("emb-${schemaType.fixedObjectName}", event.name)
    }

    @Test
    fun `session part span events are dropped when the event limit is reached`() {
        currentSessionPartSpan.readySession()
        val current = checkNotNull(currentSessionPartSpan.current())
        currentSessionPartSpan.canAddEventResult = false

        assertFalse(impl.addSessionPartEvent(SchemaType.Breadcrumb("Hi"), 5))
        assertTrue((current as FakeEmbraceSdkSpan).events.isEmpty())
        assertFalse(sessionDataUpdated)
    }

    @Test
    fun `only breadcrumbs are counted against the breadcrumb limit`() {
        currentSessionPartSpan.readySession()
        impl.addSessionPartEvent(SchemaType.Breadcrumb("Hi"), 5)
        impl.addSessionPartEvent(SchemaType.View("MyActivity"), 6)
        impl.addSessionPartEvent(
            SchemaType.PushNotification(title = "title", type = "notif", body = "body", id = "id", from = "from", priority = 1),
            7,
        )

        assertEquals(listOf(true, false, false), currentSessionPartSpan.canAddEventCalls)
    }

    @Test
    fun `test session part span attributes`() {
        currentSessionPartSpan.readySession()
        val current = checkNotNull(currentSessionPartSpan.current())
        impl.addSessionPartAttribute("foo", "bar")
        assertEquals("bar", current.attributes()["foo"])
        verifyAndResetSessionUpdate()

        impl.removeSessionPartAttribute("foo")
        assertNull(current.attributes()["foo"])
        verifyAndResetSessionUpdate()
    }

    @Test
    fun `sdk logs carry a context mark with an explicit-time flag and use the emit time as observed time`() {
        val schemaType = Log(TelemetryAttributes(customAttributes = null))
        impl.addLog(schemaType = schemaType, severity = LogSeverity.INFO, message = "timed-now")
        clock.tick(1_000)
        impl.addLog(schemaType = schemaType, severity = LogSeverity.INFO, message = "given-a-time", timestampMs = 5L)
        // an explicit timestamp of zero is still explicit
        impl.addLog(schemaType = schemaType, severity = LogSeverity.INFO, message = "given-zero", timestampMs = 0L)

        val marks = logger.logs.map { checkNotNull(SdkLogMark.from(checkNotNull(it.context))) }
        assertEquals(listOf(false, true, true), marks.map { it.givenTime })
        assertTrue(marks.none { it.otherProcess || it.appReceiversOnly })
        assertEquals(logger.logs[0].observedTimestamp, logger.logs[0].timestamp)
        assertEquals(5L.millisToNanos(), logger.logs[1].timestamp)
        assertEquals(clock.now().millisToNanos(), logger.logs[1].observedTimestamp)
        assertEquals(0L, logger.logs[2].timestamp)
    }

    @Test
    fun `dead-process state stamp is scoped to its own log even if the emit throws`() {
        val schemaType = Log(TelemetryAttributes(customAttributes = null))
        val dead = StateStamp(
            StateSnapshot.of(sequence = 42, names = listOf("network"), values = listOf("none"), generated = listOf(false)),
            listOf("network"),
        )
        val failing = TelemetryDestinationImpl(
            clock = clock,
            spanService = spanService,
            loggerSupplier = { error("the send failed") },
            currentSessionPartSpan = currentSessionPartSpan,
        )
        assertThrows(IllegalStateException::class.java) {
            failing.addLog(schemaType, LogSeverity.ERROR, "crash", process = LogProcess.Dead(dead))
        }
        // nothing of it was left where a later log of this process could pick it up
        assertNull(SdkLogMark.from(currentContext()))
        failing.sessionUpdateAction = null

        impl.addLog(schemaType, LogSeverity.ERROR, "crash", process = LogProcess.Dead(dead))
        impl.addLog(schemaType = schemaType, severity = LogSeverity.INFO, message = "of-this-process")

        val (crash, own) = logger.logs.map { checkNotNull(SdkLogMark.from(checkNotNull(it.context))) }
        assertTrue(crash.otherProcess)
        assertEquals(dead, crash.otherProcessState)
        assertFalse(own.otherProcess)
        assertNull(own.otherProcessState)
    }

    private fun verifyAndResetSessionUpdate() {
        assertTrue(sessionDataUpdated)
        sessionDataUpdated = false
    }

    private companion object {
        const val REMOTE_TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
        const val REMOTE_SPAN_ID = "b7ad6b7169203331"
    }
}
