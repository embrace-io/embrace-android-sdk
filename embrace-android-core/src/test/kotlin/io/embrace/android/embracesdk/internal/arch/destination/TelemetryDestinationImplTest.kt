package io.embrace.android.embracesdk.internal.arch.destination

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.assertNonSystemStateValue
import io.embrace.android.embracesdk.assertions.assertSystemStateValue
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeClock.Companion.DEFAULT_FAKE_CURRENT_TIME
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeLogRecord
import io.embrace.android.embracesdk.fakes.FakeOpenTelemetryLogger
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.fakes.FakeSpanService
import io.embrace.android.embracesdk.fakes.TestState
import io.embrace.android.embracesdk.fakes.TestStateValue
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.getTraceIdFromTraceparent
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.arch.attrs.asPair
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.SpanEventImpl
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.Log
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.injection.createOtelSdkConfig
import io.embrace.android.embracesdk.internal.otel.logs.LogSinkImpl
import io.embrace.android.embracesdk.internal.otel.sdk.hasEmbraceAttribute
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.otel.toEmbracePayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.semconv.EmbStateTransitionAttributes
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.tracing.StatusCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        with(span.parentContext.extractSpan().spanContext) {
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
        assertEquals(REMOTE_TRACE_ID, span.parentContext.extractSpan().spanContext.traceId)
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
        assertFalse(span.parentContext.extractSpan().spanContext.isValid)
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

    private fun verifyAndResetSessionUpdate() {
        assertTrue(sessionDataUpdated)
        sessionDataUpdated = false
    }

    private companion object {
        const val REMOTE_TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
        const val REMOTE_SPAN_ID = "b7ad6b7169203331"
        const val HANDLED_AT = "emb.observed_time_unix_nano"
    }

    @Test
    fun `the handling moment is recorded only for logs with a caller-supplied time, regardless of clock movement`() {
        val logSink = LogSinkImpl(FakeErrorHandler())
        val handlingClock = CountingClock(clock)
        val processor = createOtelSdkConfig(
            spanRepository = SpanRepository(FakeErrorHandler()),
            logSink = logSink,
            instrumentedConfig = FakeInstrumentedConfig(),
            systemInfo = SystemInfo(),
            uuidSource = TestUuidSource(),
            errorHandler = FakeErrorHandler(),
            sdkClock = handlingClock,
        ).logRecordProcessor
        val logger = SlowLogger(processor, clock)
        val destination = TelemetryDestinationImpl(clock, spanService, { logger }, currentSessionPartSpan)

        // no time supplied, and the clock has moved on by the time the record is handled
        logger.delayMs = 5
        destination.addLog(Log(TelemetryAttributes()), LogSeverity.INFO, "untimed")

        // a time supplied that is the very moment the record is handled
        logger.delayMs = 0
        destination.addLog(Log(TelemetryAttributes()), LogSeverity.INFO, "timed now", timestampMs = clock.now())
        val nowCallAt = clock.now()

        // a time supplied from the past, with the clock moving on between the log call and the handling of its record
        logger.delayMs = 5
        val past = clock.now() - 60_000
        val earlierCallAt = clock.now()
        destination.addLog(Log(TelemetryAttributes()), LogSeverity.INFO, "timed earlier", timestampMs = past)

        // none of the SDK's own logs made the processor consult the clock
        assertEquals(0, handlingClock.reads)

        // the record keeps the caller's timestamp, and its observed timestamp is the clock reading from when the log call ran
        val earlier = logger.records.single { it.body == "timed earlier" }
        assertEquals(past.millisToNanos(), earlier.timestamp)
        assertEquals(earlierCallAt.millisToNanos(), earlier.observedTimestamp)

        // a record made elsewhere with its timestamp set gets the clock reading from when it is handled
        logger.delayMs = 5
        logger.emit(body = "from elsewhere", timestamp = past.millisToNanos())
        val elsewhereHandledAt = clock.now()
        assertEquals(1, handlingClock.reads)
        logger.emit(body = "from elsewhere, no time")
        assertEquals(1, handlingClock.reads)

        val stored = logSink.logsForNextBatch().associateBy { it.body }
        fun handledAtOf(
            body: String,
        ) = stored.getValue(body).attributes.orEmpty().singleOrNull { it.key == HANDLED_AT }?.data
        assertNull(handledAtOf("untimed"))
        assertEquals(nowCallAt.millisToNanos().toString(), handledAtOf("timed now"))

        // for the SDK's own log the value stored and the record's observed timestamp are one and the same reading
        assertEquals(earlier.observedTimestamp.toString(), handledAtOf("timed earlier"))
        assertEquals(past.millisToNanos(), stored.getValue("timed earlier").timeUnixNano)
        assertEquals(elsewhereHandledAt.millisToNanos().toString(), handledAtOf("from elsewhere"))
        assertNull(handledAtOf("from elsewhere, no time"))
    }

    @Test
    fun `what a log call notes for its own record survives other records made on the same thread in the meantime`() {
        val logSink = LogSinkImpl(FakeErrorHandler())
        val handlingClock = CountingClock(clock)
        val processor = createOtelSdkConfig(
            spanRepository = SpanRepository(FakeErrorHandler()),
            logSink = logSink,
            instrumentedConfig = FakeInstrumentedConfig(),
            systemInfo = SystemInfo(),
            uuidSource = TestUuidSource(),
            errorHandler = FakeErrorHandler(),
            sdkClock = handlingClock,
        ).logRecordProcessor
        val logger = SlowLogger(processor, clock)
        val destination = TelemetryDestinationImpl(clock, spanService, { logger }, currentSessionPartSpan)
        val past = clock.now() - 60_000

        // a second SDK log, this one with a time, is made while the first one's record is still on its way to the processor
        logger.beforeHandled = {
            destination.addLog(Log(TelemetryAttributes()), LogSeverity.INFO, "inner, timed", timestampMs = past)
        }
        destination.addLog(Log(TelemetryAttributes()), LogSeverity.INFO, "outer, untimed")
        assertEquals(0, handlingClock.reads)

        // a record from elsewhere, with a time, is made while the processor's caller is still inside an SDK log call
        logger.afterHandled = { logger.emit(body = "elsewhere, inside an SDK log", timestamp = past.millisToNanos()) }
        destination.addLog(Log(TelemetryAttributes()), LogSeverity.INFO, "second outer, untimed")
        assertEquals(1, handlingClock.reads)

        // an SDK log whose record is lost on the way leaves nothing behind for the next record on the thread
        logger.dropNext = true
        destination.addLog(Log(TelemetryAttributes()), LogSeverity.INFO, "lost")
        logger.emit(body = "elsewhere, after a lost one", timestamp = past.millisToNanos())
        assertEquals(2, handlingClock.reads)

        // a time of zero is still a time somebody supplied
        destination.addLog(Log(TelemetryAttributes()), LogSeverity.INFO, "timed at zero", timestampMs = 0)
        assertEquals(2, handlingClock.reads)

        val stored = logSink.logsForNextBatch().associateBy { it.body }
        fun hasHandledAt(body: String) = stored.getValue(body).attributes.orEmpty().any { it.key == HANDLED_AT }
        assertFalse(hasHandledAt("outer, untimed"))
        assertTrue(hasHandledAt("inner, timed"))
        assertFalse(hasHandledAt("second outer, untimed"))
        assertTrue(hasHandledAt("elsewhere, inside an SDK log"))
        assertTrue(hasHandledAt("elsewhere, after a lost one"))
        assertTrue(hasHandledAt("timed at zero"))
        assertNull(stored["lost"])
    }

    /**
     * Hands each record to [processor] the way the real logger does, after letting [delayMs] pass on the clock.
     */
    private class SlowLogger(private val processor: LogRecordProcessor, private val clock: FakeClock) : Logger {
        private val rootContext: Context = FakeEmbraceSdkSpan(name = "any").parentContext
        val records = ArrayList<FakeReadWriteLogRecord>()
        var delayMs = 0L

        /** Runs once, after the next record is made and before the processor is given it. */
        var beforeHandled: (() -> Unit)? = null

        /** Runs once, after the processor has been given the next record and before the emit returns. */
        var afterHandled: (() -> Unit)? = null

        /** Whether the next record is lost before the processor sees it. */
        var dropNext = false

        override fun enabled(context: Context?, severityNumber: SeverityNumber?, eventName: String?): Boolean = true

        override fun emit(
            body: Any?,
            eventName: String?,
            timestamp: Long?,
            observedTimestamp: Long?,
            context: Context?,
            severityNumber: SeverityNumber?,
            severityText: String?,
            exception: Throwable?,
            attributes: (AttributesMutator.() -> Unit)?,
        ) {
            val record = FakeReadWriteLogRecord(
                body = body,
                timestamp = timestamp,
                observedTimestamp = observedTimestamp,
                severityNumber = severityNumber,
                severityText = severityText,
            )
            attributes?.invoke(record)
            records.add(record)
            clock.tick(delayMs)
            beforeHandled?.also { beforeHandled = null }?.invoke()
            if (dropNext) {
                dropNext = false
                return
            }
            processor.onEmit(record, context ?: rootContext)
            afterHandled?.also { afterHandled = null }?.invoke()
        }
    }

    private class CountingClock(private val delegate: Clock) : Clock {
        var reads = 0
            private set

        override fun now(): Long {
            reads++
            return delegate.now()
        }
    }
}
