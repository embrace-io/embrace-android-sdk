package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.assertions.validateLinkToSpan
import io.embrace.android.embracesdk.assertions.validateSystemLink
import io.embrace.android.embracesdk.concurrency.runActionsConcurrently
import io.embrace.android.embracesdk.concurrency.runConcurrently
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSpan
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.fakes.fakeOpenTelemetry
import io.embrace.android.embracesdk.fixtures.MAX_LENGTH_ATTRIBUTE_KEY
import io.embrace.android.embracesdk.fixtures.MAX_LENGTH_ATTRIBUTE_KEY_FOR_INTERNAL_SPAN
import io.embrace.android.embracesdk.fixtures.MAX_LENGTH_ATTRIBUTE_VALUE
import io.embrace.android.embracesdk.fixtures.MAX_LENGTH_ATTRIBUTE_VALUE_FOR_INTERNAL_SPAN
import io.embrace.android.embracesdk.fixtures.MAX_LENGTH_EVENT_NAME
import io.embrace.android.embracesdk.fixtures.TOO_LONG_ATTRIBUTE_KEY
import io.embrace.android.embracesdk.fixtures.TOO_LONG_ATTRIBUTE_KEY_FOR_INTERNAL_SPAN
import io.embrace.android.embracesdk.fixtures.TOO_LONG_ATTRIBUTE_VALUE
import io.embrace.android.embracesdk.fixtures.TOO_LONG_ATTRIBUTE_VALUE_FOR_INTERNAL_SPAN
import io.embrace.android.embracesdk.fixtures.TOO_LONG_EVENT_NAME
import io.embrace.android.embracesdk.fixtures.TOO_LONG_SPAN_NAME
import io.embrace.android.embracesdk.fixtures.TRUNCATED_TOO_LONG_ATTRIBUTE_KEY
import io.embrace.android.embracesdk.fixtures.TRUNCATED_TOO_LONG_ATTRIBUTE_KEY_FOR_INTERNAL_SPAN
import io.embrace.android.embracesdk.fixtures.TRUNCATED_TOO_LONG_ATTRIBUTE_VALUE
import io.embrace.android.embracesdk.fixtures.TRUNCATED_TOO_LONG_ATTRIBUTE_VALUE_FOR_INTERNAL_SPAN
import io.embrace.android.embracesdk.fixtures.TRUNCATED_TOO_LONG_EVENT_NAME
import io.embrace.android.embracesdk.fixtures.TRUNCATED_TOO_LONG_SPAN_NAME
import io.embrace.android.embracesdk.fixtures.fakeContextKey
import io.embrace.android.embracesdk.fixtures.maxSizeEventAttributes
import io.embrace.android.embracesdk.fixtures.tooBigEventAttributes
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.LinkType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.createSdkOtelInstance
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.id.OtelIds
import io.embrace.android.embracesdk.internal.otel.sdk.loadOtelSdkFactories
import io.embrace.android.embracesdk.internal.otel.sdk.toEmbraceObjectName
import io.embrace.android.embracesdk.internal.otel.sdk.toEmbracePayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.truncatedStacktraceText
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.spans.ErrorCode
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.getTracer
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import io.opentelemetry.kotlin.tracing.SpanCreationAction
import io.opentelemetry.kotlin.tracing.SpanKind
import io.opentelemetry.kotlin.tracing.StatusData
import io.opentelemetry.kotlin.tracing.Tracer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.util.Queue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import io.opentelemetry.kotlin.tracing.Span as OtelSpan
import io.opentelemetry.kotlin.tracing.SpanContext as OtelSpanContext

@RunWith(Parameterized::class)
internal class EmbraceSpanImplTest(
    private val otelSdkMode: OtelSdkMode,
) {
    private lateinit var fakeClock: FakeClock
    private lateinit var embraceSpan: EmbraceSdkSpan
    private lateinit var spanRepository: SpanRepository
    private lateinit var serializer: PlatformSerializer
    private lateinit var dataValidator: DataValidator
    private lateinit var tracer: Tracer
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var spanExporter: FakeSpanExporter
    private lateinit var embraceSpanFactory: EmbraceSpanFactory
    private lateinit var errorHandler: FakeErrorHandler
    private val notifications = AtomicInteger(0)
    private val updateNotified: Boolean get() = notifications.get() > 0
    private val exportedSpanAttributes: List<Map<String, Any>>
        get() = spanExporter.exportedSpans.map { it.attributes }
    private var stoppedSpanId: String? = null

    @Before
    fun setup() {
        fakeClock = FakeClock()
        val otelClock = FakeOtelKotlinClock(fakeClock)
        spanExporter = FakeSpanExporter()
        tracer = createSdkOtelInstance(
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
        ).getTracer("test-tracer")
        spanRepository = SpanRepository(FakeErrorHandler()).apply { addSpanChangeListener { notifications.incrementAndGet() } }
        serializer = TestPlatformSerializer()
        telemetryService = FakeInternalTelemetryService()
        dataValidator = DataValidator(telemetryService = telemetryService)
        errorHandler = FakeErrorHandler()
        embraceSpanFactory = EmbraceSpanFactoryImpl(
            openTelemetryClock = otelClock,
            spanRepository = spanRepository,
            dataValidator = dataValidator,
            stopCallback = ::stopCallback,
            redactionFunction = ::redactionFunction,
            telemetryService = telemetryService,
            errorHandler = errorHandler,
        )
        embraceSpan = embraceSpanFactory.create(
            otelSpanStartArgs = OtelSpanStartArgs(
                name = EXPECTED_SPAN_NAME,
                type = EmbType.Performance.Default,
                internal = false,
                private = false,
                tracer = tracer,
                openTelemetry = fakeOpenTelemetry(otelSdkMode),
            ),
        )
        fakeClock.tick(100)
    }

    @Test
    fun `validate default state`() {
        with(embraceSpan) {
            assertFalse(spanContext.isValid)
            assertFalse(isValid)
            assertEquals("0".repeat(32), traceId)
            assertEquals("0".repeat(16), spanId)
            assertFalse(isRecording)
            assertFalse(addEvent("eventName"))
            assertFalse(setAttribute("first", "value"))
            assertEquals(0, spanRepository.getActiveEmbraceSpans().size)
            assertEquals(0, spanRepository.getCompletedEmbraceSpans().size)
            assertEquals(SpanKind.INTERNAL, spanKind)
            assertNull(embraceSpan.snapshot())
            assertNull(embraceSpan.asW3cTraceParent())
        }
        assertFalse(updateNotified)
        assertNull(stoppedSpanId)
    }

    @Test
    fun `validate span started state`() {
        with(embraceSpan) {
            assertTrue(start())
            val expectedStartTimeMs = fakeClock.now()
            assertFalse(start())
            assertNotNull(traceId)
            assertNotNull(spanId)
            with(spanContext) {
                assertEquals(embraceSpan.traceId, traceId)
                assertEquals(embraceSpan.spanId, spanId)
                assertTrue(isValid)
                assertFalse(isRemote)
                assertTrue(traceFlags.isSampled)
            }
            assertTrue(isRecording)
            assertEquals(EXPECTED_SPAN_NAME, name())
            assertEquals(SpanKind.INTERNAL, spanKind)
            assertEquals(expectedStartTimeMs, getStartTimeMs())
            assertEquals("emb.type", attributes().entries.single().key)
            assertSnapshot(expectedStartTimeMs = expectedStartTimeMs, expectedEndTimeMs = null)
            assertTrue(addEvent("eventName"))
            assertTrue(setAttribute("first", "value"))
            assertSnapshot(
                expectedStartTimeMs = expectedStartTimeMs,
                expectedEndTimeMs = null,
                eventCount = 1,
                expectedCustomAttributeCount = 1,
            )
            assertEquals("00-$traceId-$spanId-01", embraceSpan.asW3cTraceParent())
            assertEquals(1, spanRepository.getActiveEmbraceSpans().size)
            assertEquals(0, spanRepository.getCompletedEmbraceSpans().size)
        }
        assertTrue(updateNotified)
        assertNull(stoppedSpanId)
    }

    @Test
    fun `validate span stopped state`() {
        with(embraceSpan) {
            assertTrue(start())
            val expectedStartTimeMs = fakeClock.now()
            fakeClock.tick(200)
            assertTrue(end())
            val expectedEndTimeMs = fakeClock.now()
            assertSnapshot(
                expectedStartTimeMs = expectedStartTimeMs,
                expectedEndTimeMs = expectedEndTimeMs,
            )
            validateStoppedSpan()
        }
    }

    @Test
    fun `a discarded span is never exported or tracked`() {
        with(embraceSpan) {
            assertFalse(discard())
            assertTrue(start())
            val notificationsBefore = notifications.get()

            assertTrue(discard())
            assertFalse(isRecording)
            assertTrue(spanRepository.getActiveEmbraceSpans().isEmpty())
            assertTrue(spanRepository.getCompletedEmbraceSpans().isEmpty())
            assertEquals(notificationsBefore + 1, notifications.get())

            assertFalse(discard())
            assertFalse(end())
        }
        assertTrue(spanExporter.exportedSpans.isEmpty())
        assertNull(stoppedSpanId)
    }

    @Test
    fun `validate starting and stopping span with specific times`() {
        with(embraceSpan) {
            val expectedStartTimeMs = fakeClock.now() + 1000
            val expectedEndTimeMs = fakeClock.now() + 5700
            assertTrue(start(startTimeMs = expectedStartTimeMs))
            assertTrue(end(errorCode = ErrorCode.Failure, endTimeMs = expectedEndTimeMs))
            assertSnapshot(
                expectedStartTimeMs = expectedStartTimeMs,
                expectedEndTimeMs = expectedEndTimeMs,
                expectedStatus = Span.Status.Error,
            )
            validateStoppedSpan()
        }
    }

    @Test
    fun `starting and stopping span with nanosecond timestamps`() {
        with(embraceSpan) {
            val expectedStartTimeMs = fakeClock.now() + 99
            val expectedEndTimeMs = fakeClock.now() + 505
            assertTrue(start(startTimeMs = expectedStartTimeMs.millisToNanos()))
            assertTrue(end(errorCode = ErrorCode.Failure, endTimeMs = expectedEndTimeMs.millisToNanos()))
            assertSnapshot(
                expectedStartTimeMs = expectedStartTimeMs,
                expectedEndTimeMs = expectedEndTimeMs,
                expectedStatus = Span.Status.Error,
            )
            validateStoppedSpan()
        }
    }

    @Test
    fun `check adding events`() {
        with(embraceSpan) {
            assertTrue(start())
            assertTrue(addEvent(name = ""))
            assertTrue(addEvent(name = "current event"))
            assertTrue(
                addEvent(
                    name = "second current event",
                    timestampMs = null,
                    attributes = mapOf(Pair("key", "value"), Pair("key2", "value1")),
                ),
            )
            assertTrue(addEvent(name = "past event", timestampMs = fakeClock.now() - 1L, attributes = emptyMap()))
            assertTrue(
                addEvent(
                    name = "future event",
                    timestampMs = fakeClock.now() + 2L,
                    mapOf(Pair("key", "value"), Pair("key2", "value1")),
                ),
            )
            assertTrue(updateNotified)
        }
    }

    @Test
    fun `check adding custom links`() {
        with(embraceSpan) {
            assertTrue(start())
            val linkedSpan = FakeEmbraceSdkSpan.stopped()
            val spanContext = linkedSpan.spanContext.toOtelSpanContext()
            assertTrue(embraceSpan.addLink(spanContext))
            assertTrue(updateNotified)
        }
    }

    @Test
    fun `check adding system links`() {
        with(embraceSpan) {
            assertTrue(start())
            val linkedSpan = FakeEmbraceSdkSpan.stopped()
            val spanContext = linkedSpan.spanContext.toOtelSpanContext()
            assertTrue(embraceSpan.addSystemLink(spanContext, LinkType.PreviousSessionPart))
            assertTrue(updateNotified)
        }
    }

    @Test
    fun `span name update`() {
        with(embraceSpan) {
            assertTrue(embraceSpan.setName(TOO_LONG_SPAN_NAME))
            assertEquals(TRUNCATED_TOO_LONG_SPAN_NAME, embraceSpan.name())
            assertTrue(embraceSpan.setName("new-name"))
            assertFalse(embraceSpan.setName(""))
            assertFalse(embraceSpan.setName(" "))
            assertTrue(start())
            assertEquals("new-name", embraceSpan.name())
            assertEquals("new-name", embraceSpan.snapshot()?.name)
            assertTrue(embraceSpan.setName("new-new-name"))
            assertEquals("new-new-name", embraceSpan.name())
            assertEquals("new-new-name", embraceSpan.snapshot()?.name)
            assertTrue(end())
            assertFalse(embraceSpan.setName("failed-to-update"))
            assertEquals("new-new-name", embraceSpan.name())
            assertEquals("new-new-name", embraceSpan.snapshot()?.name)
            assertTrue(updateNotified)
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun `deprecated addAttribute and updateName still apply`() {
        with(embraceSpan) {
            assertTrue(start())
            assertTrue(addAttribute("key", "first"))
            assertTrue(addAttribute("key", "second"))
            assertTrue(updateName("renamed"))
            assertTrue(end())
        }
        assertEquals("renamed", embraceSpan.name())
        assertEquals("second", exportedSpanAttributes.single()["key"])
    }

    @Test
    fun `recorded exceptions keep their attributes first and beside the caller's 10`() {
        val timestampNanos = fakeClock.now().millisToNanos()
        val firstException = IllegalStateException("oops")
        val firstExceptionStackTrace = firstException.truncatedStacktraceText()
        val secondException = RuntimeException("haha", firstException)
        val secondExceptionStackTrace = secondException.truncatedStacktraceText()

        with(embraceSpan) {
            assertFalse(recordException(exception = IllegalStateException()))
            assertTrue(start())
            assertTrue(recordException(exception = firstException))
            assertTrue(recordException(exception = secondException, attributes = mapOf("myKey" to "myValue")))
            assertTrue(
                recordException(
                    exception = RuntimeException("full"),
                    attributes = tooBigEventAttributes + (ExceptionAttributes.EXCEPTION_MESSAGE to "custom"),
                ),
            )
            assertEquals(3, events().size)
            assertTrue(updateNotified)
        }

        with(checkNotNull(embraceSpan.snapshot())) {
            val sanitizedEvents = checkNotNull(events)
            assertEquals(3, sanitizedEvents.size)
            with(sanitizedEvents[0]) {
                assertEquals(dataValidator.otelLimitsConfig.getExceptionEventName(), name)
                val attrs = checkNotNull(attributes)
                assertEquals(timestampNanos, timestampNanos)
                assertEquals(
                    IllegalStateException::class.java.canonicalName,
                    attrs.single { it.key == ExceptionAttributes.EXCEPTION_TYPE }.data,
                )
                assertEquals("oops", attrs.single { it.key == ExceptionAttributes.EXCEPTION_MESSAGE }.data)
                assertEquals(
                    firstExceptionStackTrace,
                    attrs.single { it.key == ExceptionAttributes.EXCEPTION_STACKTRACE }.data,
                )
            }
            with(sanitizedEvents[1]) {
                assertEquals(dataValidator.otelLimitsConfig.getExceptionEventName(), name)
                val attrs = checkNotNull(attributes)
                assertEquals(timestampNanos, timestampNanos)
                assertEquals(
                    RuntimeException::class.java.canonicalName,
                    attrs.single { it.key == ExceptionAttributes.EXCEPTION_TYPE }.data,
                )
                assertEquals("haha", attrs.single { it.key == ExceptionAttributes.EXCEPTION_MESSAGE }.data)
                assertEquals("myValue", attrs.single { it.key == "myKey" }.data)
                assertEquals(
                    secondExceptionStackTrace,
                    attrs.single { it.key == ExceptionAttributes.EXCEPTION_STACKTRACE }.data,
                )
            }
            with(sanitizedEvents[2]) {
                val expectedKeys = listOf(
                    ExceptionAttributes.EXCEPTION_TYPE,
                    ExceptionAttributes.EXCEPTION_MESSAGE,
                    ExceptionAttributes.EXCEPTION_STACKTRACE,
                ) + tooBigEventAttributes.keys.take(dataValidator.otelLimitsConfig.getMaxEventAttributeCount())
                val attrs = checkNotNull(attributes)
                assertEquals(expectedKeys, attrs.map { it.key })
                assertEquals("full", attrs.single { it.key == ExceptionAttributes.EXCEPTION_MESSAGE }.data)
            }
        }

        with(embraceSpan) {
            assertTrue(end())
            assertFalse(recordException(exception = IllegalStateException()))
            // retained event data is released once the span is stopped and exported
            assertEquals(0, events().size)
        }
    }

    @Test
    fun `an exception event keeps its exception attributes ahead of 10 caller attributes, and they win a shared key`() {
        val callerAttributes = (0 until 11).associate { "key$it" to "value" } +
            (ExceptionAttributes.EXCEPTION_MESSAGE to "caller")
        with(embraceSpan) {
            assertTrue(start())
            assertTrue(recordException(exception = IllegalStateException("oops"), attributes = callerAttributes))
        }

        val attrs = checkNotNull(checkNotNull(embraceSpan.snapshot()?.events).single().attributes).associate {
            it.key to it.data
        }
        assertEquals(IllegalStateException::class.java.canonicalName, attrs[ExceptionAttributes.EXCEPTION_TYPE])
        assertEquals("oops", attrs[ExceptionAttributes.EXCEPTION_MESSAGE])
        assertNotNull(attrs[ExceptionAttributes.EXCEPTION_STACKTRACE])
        assertEquals((0 until 10).map { "key$it" }.toSet(), attrs.keys.filter { it?.startsWith("key") == true }.toSet())
    }

    @Test
    fun `recording an exception whose getters throw falls back to the type name`() {
        val exception = object : RuntimeException() {
            override val message: String get() = error("broken message")
            override fun getStackTrace(): Array<StackTraceElement> = error("broken stacktrace")
        }
        with(embraceSpan) {
            assertTrue(start())
            assertTrue(recordException(exception = exception, attributes = mapOf("myKey" to "myValue")))
        }

        val attrs = checkNotNull(checkNotNull(embraceSpan.snapshot()).events).single().attributes.orEmpty()
        assertEquals(exception.javaClass.name, attrs.single { it.key == ExceptionAttributes.EXCEPTION_TYPE }.data)
        assertEquals("myValue", attrs.single { it.key == "myKey" }.data)
        assertTrue(attrs.none { it.key == ExceptionAttributes.EXCEPTION_MESSAGE })
        assertTrue(attrs.none { it.key == ExceptionAttributes.EXCEPTION_STACKTRACE })
    }

    @Test
    fun `an exception class is named the same whether or not its getters throw`() {
        // an anonymous class has no canonical name, so it is named by its binary name, as it is when its getters throw
        val anonymous = object : RuntimeException("anonymous") {}
        with(embraceSpan) {
            assertTrue(start())
            assertTrue(recordException(exception = BrokenNestedException()))
            assertTrue(recordException(exception = NestedException()))
            assertTrue(recordException(exception = anonymous))
        }

        val types = checkNotNull(checkNotNull(embraceSpan.snapshot()).events).map { event ->
            event.attributes.orEmpty().single { it.key == ExceptionAttributes.EXCEPTION_TYPE }.data
        }
        assertEquals(
            listOf(
                BrokenNestedException::class.java.canonicalName,
                NestedException::class.java.canonicalName,
                anonymous.javaClass.name,
            ),
            types,
        )
    }

    @Test
    fun `a start that fails after the OTel span is started ends both spans`() {
        errorHandler.throwOnSdkError = false
        val otelSpan = FakeSpan()
        val span = createSpan(SingleSpanTracer(ControlledSpan(otelSpan) { error("broken setName") }))

        assertFalse(span.start())

        assertFalse(otelSpan.isRecording())
        assertFalse(span.isRecording)
        assertTrue(spanRepository.getActiveEmbraceSpans().isEmpty())
        assertEquals(listOf(SdkErrorType.SpanOperationFail.toString()), errorHandler.sdkErrorMessages.map { it.msg })
    }

    @Test
    fun `a stop racing a start clamps its end time to the start time the start sets`() {
        val inStart = CountDownLatch(1)
        val release = CountDownLatch(1)
        val span = createSpan(
            SingleSpanTracer(
                ControlledSpan {
                    inStart.countDown()
                    release.await(THREAD_JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                },
            ),
        )
        val startTimeMs = fakeClock.now()
        val starter = thread { span.start(startTimeMs) }
        inStart.await(THREAD_JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS)

        // the stop has read its end time and waits for the start, which still holds the span's lock
        val stopper = thread { span.end(endTimeMs = startTimeMs - 1000) }
        val deadline = System.currentTimeMillis() + THREAD_JOIN_TIMEOUT_MS
        while (stopper.state != Thread.State.BLOCKED && System.currentTimeMillis() < deadline) {
            Thread.yield()
        }
        release.countDown()
        starter.join(THREAD_JOIN_TIMEOUT_MS)
        stopper.join(THREAD_JOIN_TIMEOUT_MS)

        assertEquals(startTimeMs.millisToNanos(), span.snapshot()?.endTimeNanos)
    }

    @Test
    fun `span operations that throw are tracked rather than crashing the caller`() {
        errorHandler.throwOnSdkError = false
        val brokenMap = object : AbstractMap<String, String>() {
            override val entries: Set<Map.Entry<String, String>> get() = error("broken map")
        }
        with(embraceSpan) {
            assertTrue(start())
            assertFalse(addEvent("event", null, brokenMap))
            assertFalse(recordException(RuntimeException(), brokenMap))
            assertTrue(end())
        }
        assertEquals(
            listOf(SdkErrorType.SpanOperationFail.toString(), SdkErrorType.SpanOperationFail.toString()),
            errorHandler.sdkErrorMessages.map { it.msg },
        )
    }

    @Test
    fun `an attribute is stringified when set so one that throws when the span stops is still exported`() {
        with(embraceSpan) {
            assertTrue(start())
            assertTrue(setAttribute("broken", throwsAfterFirstToString()))
            assertTrue(setAttribute("ok", "value"))
            assertTrue(end())
            assertFalse(isRecording)
        }
        val exported = spanExporter.exportedSpans.single().attributes
        assertEquals("value", exported["broken"])
        assertEquals("value", exported["ok"])
        assertEquals(0, spanRepository.getActiveEmbraceSpans().size)
        assertTrue(telemetryService.appliedLimits.isEmpty())
    }

    @Test
    fun `event and link attributes are stringified when added so ones that throw when the span stops are still exported`() {
        val linkedContext = checkNotNull(FakeEmbraceSdkSpan.started().spanContext).toOtelSpanContext()
        with(embraceSpan) {
            assertTrue(start())
            assertTrue(addEvent("broken-event", null, mapOf("broken" to throwsAfterFirstToString())))
            assertTrue(addEvent("ok-event"))
            assertTrue(addLink(linkedContext, mapOf("broken" to throwsAfterFirstToString())))
            assertTrue(addLink(linkedContext, mapOf("ok" to "value")))
            assertTrue(end())
            assertFalse(isRecording)
        }
        val exported = spanExporter.exportedSpans.single()
        assertEquals(listOf("broken-event", "ok-event"), exported.events.map { it.name })
        assertEquals(mapOf("broken" to "value"), exported.events.first().attributes)
        assertEquals(listOf(mapOf("broken" to "value"), mapOf("ok" to "value")), exported.links.map { it.attributes })
        assertTrue(telemetryService.appliedLimits.isEmpty())
    }

    @Test
    fun `a self-referencing list attribute is exported without overflowing the stack`() {
        val list = mutableListOf<Any>("a")
        list.add(list)
        with(embraceSpan) {
            assertTrue(start())
            assertTrue(setAttribute("cycle", list))
            assertTrue(end())
        }
        assertEquals("[a, (this Collection)]", spanExporter.exportedSpans.single().attributes["cycle"])
    }

    @Test
    fun `retained event and link data is released when a span stops but the span remains retrievable`() {
        with(embraceSpan) {
            assertTrue(start())
            setSystemAttribute("system-key", "system-value")
            assertTrue(setAttribute("custom-key", "custom-value"))
            assertTrue(addEvent("an-event"))
            assertTrue(
                addSystemLink(
                    checkNotNull(FakeEmbraceSdkSpan.stopped().spanContext).toOtelSpanContext(),
                    LinkType.PreviousSessionPart,
                ),
            )
            assertTrue(addLink(FakeEmbraceSdkSpan.stopped()))
            assertEquals(1, events().size)
            assertEquals(2, links().size)
        }

        val spanId = checkNotNull(embraceSpan.spanId)
        assertTrue(embraceSpan.end())

        // the span is still tracked and retrievable by id, retaining its identity and attributes
        val tracked = checkNotNull(spanRepository.getEmbraceSpan(spanId))
        assertFalse(tracked.isRecording)
        assertEquals(spanId, tracked.spanId)
        assertNotNull(tracked.traceId)
        assertEquals("system-value", tracked.getSystemAttribute("system-key"))
        assertEquals("custom-value", tracked.attributes()["custom-key"])

        // but its heavier event and link data has been released
        assertEquals(0, tracked.events().size)
        assertEquals(0, tracked.links().size)
    }

    @Test
    fun `cannot stop twice irrespective of error code`() {
        with(embraceSpan) {
            assertTrue(start())
            assertTrue(end(ErrorCode.Failure))
            assertFalse(end())
            assertEquals(0, spanRepository.getActiveEmbraceSpans().size)
            assertEquals(1, spanRepository.getCompletedEmbraceSpans().size)
        }
    }

    @Test
    fun `check event limits`() {
        with(embraceSpan) {
            assertTrue(start())
            assertTrue(addEvent(name = TOO_LONG_EVENT_NAME))
            assertEquals(TRUNCATED_TOO_LONG_EVENT_NAME, events().last().name)
            assertTrue(addEvent(name = "yo", timestampMs = null, attributes = tooBigEventAttributes))
            assertEquals(10, events().last().attributes?.size)
            assertTrue(addEvent(name = MAX_LENGTH_EVENT_NAME))
            assertTrue(addEvent(name = MAX_LENGTH_EVENT_NAME, timestampMs = null, attributes = emptyMap()))
            assertTrue(addEvent(name = "yo", timestampMs = null, attributes = maxSizeEventAttributes))
            assertTrue(recordException(exception = RuntimeException()))
            repeat(dataValidator.otelLimitsConfig.getMaxCustomEventCount() - 7) {
                assertTrue(addEvent(name = "event $it"))
            }
            val eventAttributesAMap = mutableMapOf(
                Pair(TOO_LONG_ATTRIBUTE_KEY, "value"),
                Pair("key", TOO_LONG_ATTRIBUTE_VALUE),
            )
            repeat(8) {
                eventAttributesAMap["key$it"] = "value"
            }
            assertTrue(
                addEvent(
                    name = "yo",
                    timestampMs = null,
                    attributes = eventAttributesAMap,
                ),
            )
            assertFalse(addEvent("failed event"))
            assertFalse(recordException(exception = RuntimeException()))
            assertTrue(end())
        }
    }

    @Test
    fun `check adding and removing system attributes not affected by custom attributes`() {
        with(embraceSpan) {
            assertTrue(start())
            val maxCustomAttrCount = dataValidator.otelLimitsConfig.getMaxCustomAttributeCount()
            repeat(maxCustomAttrCount) {
                assertTrue(setAttribute(key = "key$it", value = "value"))
            }
            assertFalse(setAttribute(key = "failed", value = "value"))
            addSystemAttribute("system-attribute", "value")
            assertEquals("value", embraceSpan.snapshot()?.attributes?.findAttributeValue("system-attribute"))
            assertEquals(maxCustomAttrCount + 2, attributes().size)
            removeSystemAttribute("system-attribute")
            assertNull("value", embraceSpan.snapshot()?.attributes?.findAttributeValue("system-attribute"))
            assertEquals(maxCustomAttrCount + 1, attributes().size)
            assertTrue(updateNotified)
        }
    }

    @Test
    fun `check system attribute count limit`() {
        with(embraceSpan) {
            assertTrue(start())
            val max = dataValidator.otelLimitsConfig.getMaxSystemAttributeCount()
            val seeded = attributes().size
            repeat(max - seeded) {
                addSystemAttribute(key = "system-key$it", value = "value")
            }
            assertEquals(max, attributes().size)

            // a new key beyond the cap is dropped and the drop is tracked
            addSystemAttribute(key = "overflow-key", value = "value")
            assertEquals(max, attributes().size)
            assertNull(embraceSpan.snapshot()?.attributes?.findAttributeValue("overflow-key"))
            assertTrue(telemetryService.appliedLimits.contains("span_attribute" to AppliedLimitType.Drop))

            // updates to already-present keys still succeed while at the cap
            addSystemAttribute(key = "system-key0", value = "updated")
            assertEquals(max, attributes().size)
            assertEquals("updated", embraceSpan.snapshot()?.attributes?.findAttributeValue("system-key0"))
        }
    }

    @Test
    fun `check custom attribute limits`() {
        with(embraceSpan) {
            assertTrue(start())
            assertTrue(setAttribute(key = TOO_LONG_ATTRIBUTE_KEY, value = "long-key-value"))
            assertTrue(setAttribute(key = "long-value-key", value = TOO_LONG_ATTRIBUTE_VALUE))
            assertTrue(setAttribute(key = MAX_LENGTH_ATTRIBUTE_KEY, value = "value"))
            assertTrue(setAttribute(key = "key", value = MAX_LENGTH_ATTRIBUTE_VALUE))
            assertTrue(setAttribute(key = "Key", value = MAX_LENGTH_ATTRIBUTE_VALUE))
            repeat(dataValidator.otelLimitsConfig.getMaxCustomAttributeCount() - 5) {
                assertTrue(setAttribute(key = "key$it", value = "value"))
            }
            assertFalse(setAttribute(key = "failedKey", value = "value"))
            assertEquals(dataValidator.otelLimitsConfig.getMaxCustomAttributeCount() + 1, attributes().size)
            val combinedAttributes = attributes()
            with(combinedAttributes) {
                assertEquals(TRUNCATED_TOO_LONG_ATTRIBUTE_VALUE, combinedAttributes["long-value-key"])
                assertEquals("long-key-value", combinedAttributes[TRUNCATED_TOO_LONG_ATTRIBUTE_KEY])
            }

            assertTrue(updateNotified)

            // existing keys can still be replaced while at the cap, including one that was truncated when stored
            telemetryService.appliedLimits.clear()
            val notificationsAtLimit = notifications.get()
            assertTrue(setAttribute(key = "key0", value = "updated"))
            assertTrue(setAttribute(key = TOO_LONG_ATTRIBUTE_KEY, value = "updated-long-key-value"))
            assertEquals(notificationsAtLimit + 2, notifications.get())
            assertFalse(telemetryService.appliedLimits.contains("span_attribute" to AppliedLimitType.Drop))
            assertEquals(combinedAttributes.size, attributes().size)
            assertEquals("updated", attributes()["key0"])
            assertEquals("updated-long-key-value", attributes()[TRUNCATED_TOO_LONG_ATTRIBUTE_KEY])

            assertTrue(end())
            assertFalse(setAttribute(key = "key0", value = "too-late"))
            assertEquals("updated", exportedSpanAttributes.single()["key0"])
        }
    }

    @Test
    fun `check internal span attribute key and value limits`() {
        embraceSpan = createInternalEmbraceSdkSpan()
        with(embraceSpan) {
            assertTrue(start())
            assertTrue(setAttribute(key = TOO_LONG_ATTRIBUTE_KEY_FOR_INTERNAL_SPAN, value = "long-key-value"))
            assertTrue(setAttribute(key = "long-value-key", value = TOO_LONG_ATTRIBUTE_VALUE_FOR_INTERNAL_SPAN))
            assertTrue(setAttribute(key = MAX_LENGTH_ATTRIBUTE_KEY_FOR_INTERNAL_SPAN, value = "value"))
            assertTrue(setAttribute(key = "key", value = MAX_LENGTH_ATTRIBUTE_VALUE_FOR_INTERNAL_SPAN))
            assertTrue(setAttribute(key = "Key", value = MAX_LENGTH_ATTRIBUTE_VALUE_FOR_INTERNAL_SPAN))
            val combinedAttributes = attributes()
            with(combinedAttributes) {
                assertEquals("long-key-value", combinedAttributes[TRUNCATED_TOO_LONG_ATTRIBUTE_KEY_FOR_INTERNAL_SPAN])
                assertEquals(TRUNCATED_TOO_LONG_ATTRIBUTE_VALUE_FOR_INTERNAL_SPAN, combinedAttributes["long-value-key"])
            }
        }
    }

    @Test
    fun `reserved experiment key attribute is not settable on internal and public spans via the setAttribute method`() {
        listOf(embraceSpan, createInternalEmbraceSdkSpan()).forEach { span ->
            with(span) {
                assertTrue(start())
                assertFalse(setAttribute(key = EmbCommonAttributes.EMB_EXPERIMENTS, value = "spoof"))
                assertNull(attributes()[EmbCommonAttributes.EMB_EXPERIMENTS])
                assertNull(snapshot()?.attributes?.findAttributeValue(EmbCommonAttributes.EMB_EXPERIMENTS))
            }
        }
    }

    @Test
    fun `custom span names and attributes are cut at 128, 128 and 1024 characters and capped at 100 attributes`() {
        assertNameAndAttributeLimits(embraceSpan, nameLength = 128, keyLength = 128, valueLength = 1024)
    }

    @Test
    fun `internal span names and attributes are cut at 2000, 1000 and 2000 characters and capped at 100 attributes`() {
        assertNameAndAttributeLimits(createInternalEmbraceSdkSpan(), nameLength = 2000, keyLength = 1000, valueLength = 2000)
    }

    @Test
    fun `custom span events keep 10 attributes and system events 20, cut at 128 and 1024 characters, stack traces at 32768`() {
        assertEventLimits(embraceSpan, keyLength = 128, valueLength = 1024)
    }

    @Test
    fun `internal span events keep 10 attributes and system events 20, cut at 1000 and 2000 characters, stack traces at 32768`() {
        assertEventLimits(createInternalEmbraceSdkSpan(), keyLength = 1000, valueLength = 2000)
    }

    @Test
    fun `link attributes take the custom limits on every span and system link attributes are cut only on export`() {
        listOf(embraceSpan, createInternalEmbraceSdkSpan()).forEach { span ->
            telemetryService.appliedLimits.clear()
            spanExporter.exportedSpans.clear()
            val linkedContext = checkNotNull(FakeEmbraceSdkSpan.started().spanContext).toOtelSpanContext()
            val customAttributes =
                linkedMapOf<String, Any>("o".repeat(129) to "long-key", "long-value" to "w".repeat(1025))
            repeat(99) { customAttributes["key$it"] = "value" }
            with(span) {
                assertTrue(start())
                assertTrue(addLink(linkedContext, customAttributes))
                assertTrue(addSystemLink(linkedContext, LinkType.PreviousSessionPart, mapOf("system" to "s".repeat(1025))))
                repeat(9) { assertTrue(addLink(FakeEmbraceSdkSpan.stopped())) }
                assertFalse(addLink(FakeEmbraceSdkSpan.stopped()))
                repeat(99) { assertTrue(addSystemLink(linkedContext, LinkType.PreviousSessionPart)) }
                assertFalse(addSystemLink(linkedContext, LinkType.PreviousSessionPart))
            }
            val expectedCustom = mapOf("o".repeat(125) + "..." to "long-key", "long-value" to "w".repeat(1021) + "...") +
                (0 until 98).associate { "key$it" to "value" }
            val snapshotLinks = checkNotNull(checkNotNull(span.snapshot()).links).map {
                checkNotNull(it.attributes).toEmbracePayload()
            }
            assertEquals(expectedCustom, snapshotLinks.single { it.containsKey("long-value") })
            assertEquals("s".repeat(1025), snapshotLinks.single { it.containsKey("system") }["system"])

            assertTrue(span.end())
            val exportedLinks = spanExporter.exportedSpans.single().links.map { it.attributes }
            assertEquals(expectedCustom, exportedLinks.single { it.containsKey("long-value") })
            assertEquals("s".repeat(1021) + "...", exportedLinks.single { it.containsKey("system") }["system"])
            assertEquals(
                listOf(
                    "span_attribute" to AppliedLimitType.TruncateAttributes,
                    "span_attribute_key" to AppliedLimitType.TruncateString,
                    "span_attribute_value" to AppliedLimitType.TruncateString,
                    "span_link" to AppliedLimitType.Drop,
                    "span_link" to AppliedLimitType.Drop,
                    "span_attribute_value" to AppliedLimitType.TruncateString,
                ),
                telemetryService.appliedLimits,
            )
        }
    }

    @Test
    fun `invalid link without attributes or trace state is rejected without using a slot`() {
        assertTrue(embraceSpan.start())
        repeat(dataValidator.otelLimitsConfig.getMaxCustomLinkCount()) {
            assertFalse(embraceSpan.addLink(invalidEmbraceSpanContext))
        }
        assertTrue(embraceSpan.addLink(FakeEmbraceSdkSpan.stopped()))
        assertEquals(1, embraceSpan.snapshot()?.links?.size)
    }

    @Test
    fun `invalid link with attributes is recorded`() {
        assertTrue(embraceSpan.start())
        assertTrue(embraceSpan.addLink(invalidEmbraceSpanContext, mapOf("key" to "value")))
        assertEquals(1, embraceSpan.snapshot()?.links?.size)
    }

    @Test
    fun `invalid link with trace state is recorded`() {
        val invalidWithTraceState = OtelSpanContext.create("0".repeat(32), "0".repeat(16)) {
            traceState { put("vendor", "value") }
        }.toEmbraceSpanContext()
        assertTrue(embraceSpan.start())
        assertTrue(embraceSpan.addLink(invalidWithTraceState))
        assertEquals(1, embraceSpan.snapshot()?.links?.size)
    }

    @Test
    fun `validate full snapshot`() {
        embraceSpan = createInternalEmbraceSdkSpan()
        assertTrue(embraceSpan.start())
        assertNotNull(embraceSpan.snapshot())
        with(embraceSpan) {
            val expectedStartTimeMs = fakeClock.now()
            fakeClock.tick(100)
            val expectedEventTime = fakeClock.now()
            assertTrue(
                addEvent(
                    name = EXPECTED_EVENT_NAME,
                    timestampMs = null,
                    attributes = mapOf(Pair(EXPECTED_ATTRIBUTE_NAME, EXPECTED_ATTRIBUTE_VALUE)),
                ),
            )
            assertTrue(setAttribute(key = EXPECTED_ATTRIBUTE_NAME, value = EXPECTED_ATTRIBUTE_VALUE))

            val linkedSpan = FakeEmbraceSdkSpan.stopped()
            val linkAttrs = mapOf("link-attr" to "value")
            val spanContext = linkedSpan.spanContext.toOtelSpanContext()
            assertTrue(embraceSpan.addLink(spanContext, linkAttrs))
            assertTrue(embraceSpan.addSystemLink(spanContext, LinkType.PreviousSessionPart))

            val snapshot = checkNotNull(embraceSpan.snapshot())

            assertEquals(traceId, snapshot.traceId)
            assertEquals(spanId, snapshot.spanId)
            assertEquals(OtelIds.INVALID_SPAN_ID, snapshot.parentSpanId)
            assertEquals(EXPECTED_SPAN_NAME.toEmbraceObjectName(), snapshot.name)
            assertTrue(hasEmbraceAttribute(EmbType.System.LowPower))
            assertTrue(hasEmbraceAttribute(PrivateSpan))
            assertEquals(expectedStartTimeMs.millisToNanos(), snapshot.startTimeNanos)
            assertEquals(Span.Status.Unset, snapshot.status)

            val snapshotEvent = checkNotNull(snapshot.events).single()
            assertEquals(EXPECTED_EVENT_NAME, snapshotEvent.name)
            assertEquals(expectedEventTime.millisToNanos(), snapshotEvent.timestampNanos)

            val eventAttributes =
                checkNotNull(snapshotEvent.attributes).single { !checkNotNull(it.key).startsWith("emb.") }
            assertEquals(EXPECTED_ATTRIBUTE_NAME, eventAttributes.key)
            assertEquals(EXPECTED_ATTRIBUTE_VALUE, eventAttributes.data)

            val snapshotAttributes =
                checkNotNull(snapshot.attributes).single { !checkNotNull(it.key).startsWith("emb.") }
            assertEquals(EXPECTED_ATTRIBUTE_NAME, snapshotAttributes.key)
            assertEquals(EXPECTED_ATTRIBUTE_VALUE, snapshotAttributes.data)

            // TODO: fix links to be returned in insertion order
            val snapshotLinks = checkNotNull(snapshot.links)
            snapshotLinks[1].validateLinkToSpan(checkNotNull(value = linkedSpan.snapshot()), expectedAttributes = linkAttrs)
            snapshotLinks[0].validateSystemLink(checkNotNull(linkedSpan.snapshot()), LinkType.PreviousSessionPart)
        }
    }

    @Test
    fun `start time from span start method overrides all`() {
        val wrapper = createWrapperForInternalSpan(startTimeMs = fakeClock.tick())
        embraceSpan = embraceSpanFactory.create(wrapper)

        val timePassedIn = fakeClock.tick()
        fakeClock.tick()
        assertTrue(embraceSpan.start(startTimeMs = timePassedIn))
        assertEquals(timePassedIn, embraceSpan.snapshot()?.startTimeNanos?.nanosToMillis())
    }

    @Test
    fun `OTel clock used if start time passed is zero`() {
        assertTrue(embraceSpan.start(startTimeMs = 0L))
        assertEquals(fakeClock.now().millisToNanos(), embraceSpan.snapshot()?.startTimeNanos)
    }

    @Test
    fun `OTel clock used if end time passed is zero`() {
        assertTrue(embraceSpan.start())
        val stopTimeMs = fakeClock.tick()
        assertTrue(embraceSpan.end(endTimeMs = 0L))
        assertEquals(stopTimeMs.millisToNanos(), embraceSpan.snapshot()?.endTimeNanos)
    }

    @Test
    fun `end time before start time is clamped to the start time`() {
        val startTimeMs = fakeClock.now()
        assertTrue(embraceSpan.start(startTimeMs))
        assertTrue(embraceSpan.end(endTimeMs = startTimeMs - 1000))
        val exported = spanExporter.exportedSpans.single()
        assertEquals(exported.startTimestamp, exported.endTimestamp)
        assertEquals(startTimeMs.millisToNanos(), embraceSpan.snapshot()?.endTimeNanos)
    }

    @Test
    fun `start time from span builder used if no start time passed into start method`() {
        val timeOnWrapper = fakeClock.tick()
        val wrapper = createWrapperForInternalSpan(startTimeMs = timeOnWrapper)
        embraceSpan = embraceSpanFactory.create(wrapper)
        fakeClock.tick()
        assertTrue(embraceSpan.start())
        assertEquals(timeOnWrapper, embraceSpan.snapshot()?.startTimeNanos?.nanosToMillis())
    }

    @Test
    fun `start and end times are unset until the span starts and stops`() {
        assertNull(embraceSpan.getStartTimeMs())

        val expectedStartTimeMs = fakeClock.now()
        assertTrue(embraceSpan.start())
        assertEquals(expectedStartTimeMs, embraceSpan.getStartTimeMs())
        assertNull(embraceSpan.snapshot()?.endTimeNanos)

        val expectedEndTimeMs = fakeClock.tick()
        assertTrue(embraceSpan.end())
        assertEquals(expectedStartTimeMs, embraceSpan.getStartTimeMs())
        assertEquals(expectedEndTimeMs, embraceSpan.snapshot()?.endTimeNanos?.nanosToMillis())
    }

    @Test
    fun `start time from the span builder is reported before the span starts`() {
        val timeOnWrapper = fakeClock.tick()
        embraceSpan = embraceSpanFactory.create(createWrapperForInternalSpan(startTimeMs = timeOnWrapper))

        assertEquals(timeOnWrapper, embraceSpan.getStartTimeMs())
        assertTrue(embraceSpan.start())
        assertEquals(timeOnWrapper, embraceSpan.getStartTimeMs())
    }

    @Test
    fun `validate context objects are propagated from the parent to the child span`() {
        val newParentContext = Context.root().set(fakeContextKey, "fake-value")
        val wrapper = createWrapperForInternalSpan(parentContext = newParentContext)
        embraceSpan = embraceSpanFactory.create(wrapper)

        assertNull(embraceSpan.asNewContext())
        assertTrue(embraceSpan.start())
        val newSpanContext = checkNotNull(embraceSpan.asNewContext())
        assertEquals("fake-value", newSpanContext.get(fakeContextKey))
    }

    @Test
    fun `custom attributes are redacted if their key is sensitive in span snapshots and exported spans`() {
        // given a span with a sensitive key
        embraceSpan = embraceSpanFactory.create(createWrapperForInternalSpan())
        embraceSpan.start()
        embraceSpan.setAttribute("password", "123456")
        embraceSpan.setAttribute("status", "ok")

        // when getting a span snapshot
        val snapshot = embraceSpan.snapshot()

        // then the sensitive keys should be redacted
        assertTrue(snapshot?.attributes?.any { it.key == "password" && it.data == REDACTED_LABEL } ?: false)
        assertTrue(snapshot?.attributes?.any { it.key == "status" && it.data == "ok" } ?: false)
        assertEquals(REDACTED_LABEL, embraceSpan.attributes()["password"])

        // and when the span is stopped, the attributes exported to the OTel span are redacted too
        assertTrue(embraceSpan.end())
        val exported = exportedSpanAttributes.single()
        assertEquals(REDACTED_LABEL, exported["password"])
        assertEquals("ok", exported["status"])
    }

    @Test
    fun `attributes an SDK span is created with are redacted if their key is sensitive`() {
        embraceSpan = embraceSpanFactory.create(createWrapperForInternalSpan())
        embraceSpan.start()
        embraceSpan.addSdkAttribute("password", "123456")
        embraceSpan.addSdkAttribute("status", "ok")

        assertEquals(REDACTED_LABEL, embraceSpan.attributes()["password"])
        assertTrue(embraceSpan.end())
        val exported = exportedSpanAttributes.single()
        assertEquals(REDACTED_LABEL, exported["password"])
        assertEquals("ok", exported["status"])
    }

    @Test
    fun `typed attribute values are snapshotted as their string form and exported with their type`() {
        embraceSpan = embraceSpanFactory.create(createWrapperForInternalSpan())
        embraceSpan.start()
        embraceSpan.addSystemAttribute("system-long", 5L)
        embraceSpan.setAttribute("custom-list", listOf(true, false))
        embraceSpan.setAttribute("password", 123456L)
        embraceSpan.addEvent("event", null, mapOf("event-double" to 1.0, "password" to 654321L))
        embraceSpan.addLink(checkNotNull(FakeEmbraceSdkSpan.started().spanContext).toOtelSpanContext(), mapOf("link-bool" to true))
        assertEquals(5L, embraceSpan.attributes()["system-long"])
        assertEquals(REDACTED_LABEL, embraceSpan.attributes()["password"])

        val expectedAttributes =
            mapOf("system-long" to "5", "custom-list" to "[true, false]", "password" to REDACTED_LABEL)
        val expectedEventAttributes = mapOf("event-double" to "1.0", "password" to REDACTED_LABEL)
        val snapshot = checkNotNull(embraceSpan.snapshot())
        assertEquals(expectedAttributes, snapshot.attributes?.toEmbracePayload()?.filterKeys(expectedAttributes::containsKey))
        assertEquals(expectedEventAttributes, snapshot.events?.single()?.attributes?.toEmbracePayload())
        assertEquals(mapOf("link-bool" to "true"), snapshot.links?.single()?.attributes?.toEmbracePayload())

        assertTrue(embraceSpan.end())
        val exported = spanExporter.exportedSpans.single()
        val expectedExportedAttributes =
            mapOf("system-long" to 5L, "custom-list" to listOf(true, false), "password" to REDACTED_LABEL)
        assertEquals(expectedExportedAttributes, exported.attributes.filterKeys(expectedExportedAttributes::containsKey))
        assertEquals(mapOf("event-double" to 1.0, "password" to REDACTED_LABEL), exported.events.single().attributes)
        assertEquals(mapOf("link-bool" to true), exported.links.single().attributes)
    }

    @Test
    fun `custom attributes of every type are recorded and exported as expected`() {
        assertConversionCases { key, value -> assertTrue(setAttribute(key, value)) }
    }

    @Test
    fun `system attributes of every type are recorded and exported as expected`() {
        assertConversionCases { key, value -> addSystemAttribute(key, value) }
    }

    @Test
    fun `an attribute that always throws does not lose the others`() {
        errorHandler.throwOnSdkError = false
        val broken = object {
            override fun toString(): String = error("broken toString")
        }
        with(embraceSpan) {
            assertTrue(start())
            assertTrue(setAttribute("custom-before", 1L))
            assertFalse(setAttribute("custom-broken", broken))
            assertTrue(setAttribute("custom-after", 2L))
            addSystemAttribute("system-before", 3L)
            addSystemAttribute("system-broken", broken)
            addSystemAttribute("system-after", 4L)
            assertTrue(end())
        }
        assertEquals(
            mapOf("custom-before" to 1L, "custom-after" to 2L, "system-before" to 3L, "system-after" to 4L),
            exportedSpanAttributes.single().filterKeys { it.startsWith("custom-") || it.startsWith("system-") },
        )
    }

    @Test
    fun `link attributes are unaffected by the caller mutating the map afterwards`() {
        embraceSpan.start()
        val attributes = mutableMapOf("key" to "value")
        assertTrue(embraceSpan.addLink(checkNotNull(FakeEmbraceSdkSpan.started().spanContext).toOtelSpanContext(), attributes))
        attributes.clear()
        assertEquals(mapOf("key" to "value"), checkNotNull(embraceSpan.snapshot()).links?.single()?.attributes?.toEmbracePayload())
    }

    @Test
    fun `null attribute keys and values passed from java are dropped rather than preventing the span stopping`() {
        embraceSpan.start()
        @Suppress("UNCHECKED_CAST")
        val attributes = mapOf<String?, String?>("key" to "value", "null-value" to null, null to "null-key") as Map<String, String>
        assertTrue(embraceSpan.addLink(checkNotNull(FakeEmbraceSdkSpan.started().spanContext).toOtelSpanContext(), attributes))
        assertTrue(embraceSpan.addEvent("event", null, attributes))

        assertTrue(embraceSpan.end())
        val exported = spanExporter.exportedSpans.single()
        assertEquals(mapOf("key" to "value"), exported.links.single().attributes)
        assertEquals(mapOf("key" to "value"), exported.events.single().attributes)
    }

    @Test
    fun `event attributes are redacted if their key is sensitive when getting a span snapshot`() {
        // given a span event with a sensitive key
        embraceSpan = createInternalEmbraceSdkSpan()
        embraceSpan.start()
        embraceSpan.addEvent("event", null, mapOf("password" to "123456", "status" to "ok"))
        embraceSpan.addEvent("anotherEvent", null, mapOf("password" to "654321", "someKey" to "someValue"))

        // when getting a span snapshot
        val snapshot = embraceSpan.snapshot()

        // then the sensitive keys should be redacted
        val event = snapshot?.events?.first { it.name == "event" }
        val anotherEvent = snapshot?.events?.first { it.name == "anotherEvent" }
        assertTrue(event?.attributes?.any { it.key == "password" && it.data == REDACTED_LABEL } ?: false)
        assertTrue(event?.attributes?.any { it.key == "status" && it.data == "ok" } ?: false)
        assertTrue(anotherEvent?.attributes?.any { it.key == "password" && it.data == REDACTED_LABEL } ?: false)
        assertTrue(anotherEvent?.attributes?.any { it.key == "someKey" && it.data == "someValue" } ?: false)
    }

    /**
     * The event and link counts are plain volatile Ints incremented under a lock rather than
     * AtomicIntegers, so this guards against a lost increment letting the limit be overrun, and against
     * the counters and the collections themselves diverging.
     */
    @Test
    fun `concurrent system event adds respect the limit exactly`() {
        val telemetryService = useConcurrentTelemetryService()
        embraceSpan = createInternalEmbraceSdkSpan()
        assertTrue(embraceSpan.start())

        val max = dataValidator.otelLimitsConfig.getMaxSystemEventCount()
        val attemptsPerThread = max / THREAD_COUNT + 1000
        val successes = AtomicInteger(0)
        runConcurrently(THREAD_COUNT) { threadIndex ->
            repeat(attemptsPerThread) { attempt ->
                if (embraceSpan.addSystemEvent("event-$threadIndex-$attempt", null, null)) {
                    successes.incrementAndGet()
                }
            }
        }

        assertEquals(max, successes.get())
        assertEquals(max, embraceSpan.events().size)
        assertEquals(max, checkNotNull(embraceSpan.snapshot()?.events).size)

        // every add that lost the race to the limit reported the drop exactly once
        val expectedDrops = THREAD_COUNT * attemptsPerThread - max
        assertEquals(expectedDrops, telemetryService.appliedLimits.size)
        assertTrue(telemetryService.appliedLimits.all { it == "span_event" to AppliedLimitType.Drop })
    }

    @Test
    fun `span change listener does not run while the span holds its locks`() {
        assertTrue(embraceSpan.start())
        val listenerCalls = AtomicInteger(0)
        val mutatedFromListener = CountDownLatch(1)
        val notifiedSpans = ConcurrentLinkedQueue<EmbraceSdkSpan>()

        spanRepository.addSpanChangeListener { span ->
            notifiedSpans.add(span)
            if (listenerCalls.getAndIncrement() == 0) {
                val mutator = Thread {
                    if (embraceSpan.addEvent("event-from-listener")) {
                        mutatedFromListener.countDown()
                    }
                }
                mutator.start()
                mutator.join(THREAD_JOIN_TIMEOUT_MS)
            }
        }

        assertTrue(embraceSpan.addEvent(EXPECTED_EVENT_NAME))
        assertTrue(mutatedFromListener.await(0, TimeUnit.MILLISECONDS))
        assertEquals(2, listenerCalls.get())
        assertEquals(2, embraceSpan.events().size)
        assertTrue(notifiedSpans.all { it === embraceSpan })
    }

    @Test
    fun `a span has already stopped recording when its stop is notified`() {
        val recordingWhenNotified = mutableListOf<Boolean>()
        spanRepository.addSpanChangeListener { span -> recordingWhenNotified.add(span.isRecording) }

        assertTrue(embraceSpan.start())
        assertEquals(listOf(true), recordingWhenNotified)

        assertTrue(embraceSpan.end())
        assertEquals(listOf(true, false), recordingWhenNotified)
    }

    @Test
    fun `rewriting an attribute with the value it already holds does not notify`() {
        assertTrue(embraceSpan.start())
        val afterStart = notifications.get()

        embraceSpan.addSystemAttribute("system-key", "value")
        assertEquals(afterStart + 1, notifications.get())

        embraceSpan.addSystemAttribute("system-key", "value")
        assertEquals(afterStart + 1, notifications.get())
        assertEquals("value", embraceSpan.getSystemAttribute("system-key"))
        assertTrue(telemetryService.appliedLimits.isEmpty())

        embraceSpan.addSystemAttribute("system-key", "different")
        assertEquals(afterStart + 2, notifications.get())

        // custom attributes behave the same way, but an unchanged write still reports success
        assertTrue(embraceSpan.setAttribute("custom-key", "value"))
        assertEquals(afterStart + 3, notifications.get())
        assertTrue(embraceSpan.setAttribute("custom-key", "value"))
        assertEquals(afterStart + 3, notifications.get())
        assertEquals("value", embraceSpan.attributes()["custom-key"])
    }

    @Test
    fun `removing an absent system attribute does not notify`() {
        assertTrue(embraceSpan.start())
        val afterStart = notifications.get()

        embraceSpan.removeSystemAttribute("never-set")
        assertEquals(afterStart, notifications.get())

        embraceSpan.addSystemAttribute("system-key", "value")
        embraceSpan.removeSystemAttribute("system-key")
        assertNull(embraceSpan.getSystemAttribute("system-key"))
        assertEquals(afterStart + 2, notifications.get())

        embraceSpan.removeSystemAttribute("system-key")
        assertEquals(afterStart + 2, notifications.get())
    }

    @Test
    fun `system attributes cannot be changed once the span has stopped`() {
        with(embraceSpan) {
            assertTrue(start())
            addSystemAttribute("system-key", "value")
            assertTrue(end())
            val afterStop = notifications.get()
            val dropsAfterStop = telemetryService.appliedLimits.size

            addSystemAttribute("system-key", "updated")
            addSystemAttribute("new-key", "value")
            removeSystemAttribute("system-key")

            assertEquals("value", getSystemAttribute("system-key"))
            assertNull(getSystemAttribute("new-key"))
            assertEquals(afterStop, notifications.get())

            // the two rejected adds are tracked as drops; a rejected removal has nothing to drop
            assertEquals(dropsAfterStop + 2, telemetryService.appliedLimits.size)
            assertTrue(telemetryService.appliedLimits.all { it == "span_attribute" to AppliedLimitType.Drop })
        }
    }

    @Test
    fun `status set before the span starts is applied when it starts`() {
        with(embraceSpan) {
            status = StatusData.Ok
            assertEquals(StatusData.Ok, status)
            assertEquals(0, notifications.get())

            assertTrue(start())
            assertEquals(1, notifications.get())
            assertEquals(Span.Status.Ok, checkNotNull(snapshot()).status)

            assertTrue(end())
            assertEquals(StatusData.Ok, spanExporter.exportedSpans.single { it.name == EXPECTED_SPAN_NAME }.status)
        }
    }

    @Test
    fun `status cannot be changed once the span has stopped`() {
        with(embraceSpan) {
            assertTrue(start())
            status = StatusData.Ok
            assertTrue(end())
            val afterStop = notifications.get()
            status = StatusData.Error("too late")

            assertEquals(StatusData.Ok, status)
            assertEquals(Span.Status.Ok, checkNotNull(snapshot()).status)
            assertEquals(afterStop, notifications.get())
        }
    }

    @Test
    fun `mutating a span before it starts does not notify`() {
        with(embraceSpan) {
            assertTrue(setName("new-name"))
            status = StatusData.Ok
            setSystemAttribute("system-key", "value")
            assertEquals("new-name", name())
            assertEquals("value", getSystemAttribute("system-key"))
            assertEquals(0, notifications.get())

            // a pre-start write is deferred, not rejected, so nothing is dropped
            assertTrue(telemetryService.appliedLimits.isEmpty())

            assertTrue(start())
            assertEquals(1, notifications.get())

            assertTrue(setName("newer-name"))
            assertEquals("newer-name", name())
            assertEquals(2, notifications.get())

            removeSystemAttribute("system-key")
            assertNull(getSystemAttribute("system-key"))
            assertEquals(3, notifications.get())
        }
    }

    @Test
    fun `concurrent custom attribute adds respect the limit exactly`() {
        val telemetryService = useConcurrentTelemetryService()
        embraceSpan = createInternalEmbraceSdkSpan()
        assertTrue(embraceSpan.start())

        val max = dataValidator.otelLimitsConfig.getMaxCustomAttributeCount()
        val successes = AtomicInteger(0)
        runConcurrently(CONCURRENT_THREAD_COUNT) { threadIndex ->
            repeat(CONCURRENT_OPS_PER_THREAD) { attempt ->
                if (embraceSpan.setAttribute("key-$threadIndex-$attempt", "value")) {
                    successes.incrementAndGet()
                }
            }
        }

        assertEquals(max, successes.get())
        val customAttributes = checkNotNull(embraceSpan.snapshot()?.attributes).filterNot {
            checkNotNull(it.key).startsWith("emb.")
        }
        assertEquals(max, customAttributes.size)

        // every add that lost the race to the limit reported the drop exactly once
        val expectedDrops = CONCURRENT_THREAD_COUNT * CONCURRENT_OPS_PER_THREAD - max
        assertEquals(expectedDrops, telemetryService.appliedLimits.size)
        assertTrue(telemetryService.appliedLimits.all { it == "span_attribute" to AppliedLimitType.Drop })
    }

    @Test
    fun `concurrent system attribute add remove and snapshot`() {
        embraceSpan = createInternalEmbraceSdkSpan()
        assertTrue(embraceSpan.start())

        // each writer owns its keys, so the final state of every key is decided by that writer's last op
        val writers = List(CONCURRENT_THREAD_COUNT) { writerIndex ->
            {
                repeat(CONCURRENT_OPS_PER_THREAD) { op ->
                    embraceSpan.addSystemAttribute(keptKey(writerIndex), "value-$op")
                    embraceSpan.addSystemAttribute(removedKey(writerIndex), "value-$op")
                    embraceSpan.removeSystemAttribute(keptKey(writerIndex))
                    embraceSpan.removeSystemAttribute(removedKey(writerIndex))
                }
                embraceSpan.addSystemAttribute(keptKey(writerIndex), "final-$writerIndex")
            }
        }
        val readers = List(CONCURRENT_THREAD_COUNT) {
            {
                repeat(CONCURRENT_OPS_PER_THREAD) {
                    val snapshotAttributes = checkNotNull(embraceSpan.snapshot()?.attributes)
                    assertEquals(
                        EmbType.System.LowPower.value,
                        snapshotAttributes.findAttributeValue(EmbType.System.LowPower.key),
                    )
                    assertTrue(embraceSpan.hasEmbraceAttribute(EmbType.System.LowPower))
                    snapshotAttributes.filter { checkNotNull(it.key).startsWith("owned-") }.forEach {
                        assertTrue(checkNotNull(it.data).matches(OWNED_VALUE_PATTERN))
                    }
                    embraceSpan.getSystemAttribute(keptKey(0))?.let {
                        assertTrue(it.toString().matches(OWNED_VALUE_PATTERN))
                    }
                }
            }
        }

        runActionsConcurrently(writers + readers)

        repeat(CONCURRENT_THREAD_COUNT) { writerIndex ->
            assertEquals("final-$writerIndex", embraceSpan.getSystemAttribute(keptKey(writerIndex)))
            assertNull(embraceSpan.getSystemAttribute(removedKey(writerIndex)))
        }
        val ownedAttributes = checkNotNull(embraceSpan.snapshot()?.attributes)
            .filter { checkNotNull(it.key).startsWith("owned-") }
            .associate { checkNotNull(it.key) to checkNotNull(it.data) }
        val expectedOwnedAttributes = List(CONCURRENT_THREAD_COUNT) { keptKey(it) to "final-$it" }.toMap()
        assertEquals(expectedOwnedAttributes, ownedAttributes)
        assertTrue(embraceSpan.hasEmbraceAttribute(EmbType.System.LowPower))
    }

    @Test
    fun `removeSystemAttribute racing stop`() {
        embraceSpan = createInternalEmbraceSdkSpan()
        assertTrue(embraceSpan.start())

        // the writer churns from before the stop starts until after it has finished, so the stop always lands
        // inside the add/remove churn
        val writerRunning = CountDownLatch(1)
        val stopFinished = AtomicBoolean(false)
        runActionsConcurrently(
            listOf(
                {
                    writerRunning.countDown()
                    while (!stopFinished.get()) {
                        embraceSpan.addSystemAttribute(RACY_KEY, RACY_VALUE)
                        embraceSpan.removeSystemAttribute(RACY_KEY)
                    }
                },
                {
                    try {
                        assertTrue(writerRunning.await(THREAD_JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS))
                        assertTrue(embraceSpan.end())
                    } finally {
                        stopFinished.set(true)
                    }
                },
            ),
        )

        assertFalse(embraceSpan.isRecording)
        assertFalse(embraceSpan.end())
        val exported = exportedSpanAttributes.single()
        exported[RACY_KEY]?.let {
            assertEquals(RACY_VALUE, it)
        }
        assertEquals(EmbType.System.LowPower.value, exported[EmbType.System.LowPower.key])
        embraceSpan.snapshot()?.attributes?.findAttributeValue(RACY_KEY)?.let {
            assertEquals(RACY_VALUE, it)
        }
    }

    /**
     * The fakes back their state with non-thread-safe collections, which the thousands of concurrent
     * dropped adds in the test above would corrupt.
     */
    private class ConcurrentInternalTelemetryService : InternalTelemetryService {
        val appliedLimits: Queue<Pair<String, AppliedLimitType>> = ConcurrentLinkedQueue()

        override fun onPublicApiCalled(name: String) {}

        override fun logStorageTelemetry(storageTelemetry: Map<String, String>) {}

        override fun trackAppliedLimit(telemetryType: String, limitType: AppliedLimitType) {
            appliedLimits.add(telemetryType to limitType)
        }

        override fun trackSlowCallback(name: String, durationMs: Long) {}

        override fun getAndClearTelemetryAttributes(): Map<String, String> = emptyMap()
    }

    private fun assertNameAndAttributeLimits(span: EmbraceSdkSpan, nameLength: Int, keyLength: Int, valueLength: Int) {
        val keptKey = "k".repeat(keyLength)
        val keptValue = "v".repeat(valueLength)
        with(span) {
            assertTrue(start())
            assertTrue(setName("n".repeat(nameLength)))
            assertEquals("n".repeat(nameLength), name())
            assertTrue(setName("n".repeat(nameLength + 1)))
            assertTrue(setAttribute(keptKey, "at-limit-key"))
            assertTrue(setAttribute("o".repeat(keyLength + 1), "over-limit-key"))
            assertTrue(setAttribute("at-limit-value", keptValue))
            assertTrue(setAttribute("over-limit-value", "w".repeat(valueLength + 1)))
            repeat(96) { assertTrue(setAttribute("key$it", "value")) }
            assertFalse(setAttribute("one-too-many", "value"))
        }
        val expectedName = "n".repeat(nameLength - 3) + "..."
        val expectedAttributes = mapOf(
            keptKey to "at-limit-key",
            "o".repeat(keyLength - 3) + "..." to "over-limit-key",
            "at-limit-value" to keptValue,
            "over-limit-value" to "w".repeat(valueLength - 3) + "...",
        ) + (0 until 96).associate { "key$it" to "value" }

        val snapshot = checkNotNull(span.snapshot())
        assertEquals(expectedName, snapshot.name)
        val snapshotAttributes = checkNotNull(snapshot.attributes).toEmbracePayload()
        assertEquals(expectedAttributes, snapshotAttributes.filterKeys { !it.startsWith("emb.") })

        assertTrue(span.end())
        val exported = spanExporter.exportedSpans.single()
        assertEquals(expectedName, exported.name)
        assertEquals(expectedAttributes, exported.attributes.filterKeys { !it.startsWith("emb.") })
        assertEquals(
            listOf(
                "span_name" to AppliedLimitType.TruncateString,
                "span_attribute_key" to AppliedLimitType.TruncateString,
                "span_attribute_value" to AppliedLimitType.TruncateString,
                "span_attribute" to AppliedLimitType.Drop,
            ),
            telemetryService.appliedLimits,
        )
    }

    private fun assertEventLimits(span: EmbraceSdkSpan, keyLength: Int, valueLength: Int) {
        val customAttributes = linkedMapOf<String, Any>(
            "o".repeat(keyLength + 1) to "over-limit-key",
            "over-limit-value" to "w".repeat(valueLength + 1),
        )
        repeat(9) { customAttributes["key$it"] = "value" }
        val systemAttributes = (0 until 21).associate { "system$it" to "value" }
        val exception = RuntimeException("m".repeat(valueLength + 1)).apply {
            stackTrace = Array(200) { StackTraceElement("c".repeat(200), "method", "File.kt", it) }
        }
        val stacktrace = exception.truncatedStacktraceText()
        assertTrue(stacktrace.length > 32768)
        with(span) {
            assertTrue(start())
            assertTrue(addEvent("custom", null, customAttributes))
            assertTrue(addSystemEvent("system", null, systemAttributes))
            assertTrue(recordException(exception))
            repeat(8) { assertTrue(addEvent("event$it")) }
            assertFalse(addEvent("one-too-many"))
        }
        val expected = mapOf(
            "custom" to mapOf(
                "o".repeat(keyLength - 3) + "..." to "over-limit-key",
                "over-limit-value" to "w".repeat(valueLength - 3) + "...",
            ) + (0 until 8).associate { "key$it" to "value" },
            "system" to (0 until 20).associate { "system$it" to "value" },
            "exception" to mapOf(
                ExceptionAttributes.EXCEPTION_TYPE to "java.lang.RuntimeException",
                ExceptionAttributes.EXCEPTION_MESSAGE to "m".repeat(valueLength - 3) + "...",
                // cut to 32768 characters at the end of the last whole frame
                ExceptionAttributes.EXCEPTION_STACKTRACE to stacktrace.substring(0, stacktrace.lastIndexOf('\n', 32768)),
            ),
        )
        val snapshotEvents = checkNotNull(checkNotNull(span.snapshot()).events)
        val snapshotEventAttributes = snapshotEvents.associate { it.name to checkNotNull(it.attributes).toEmbracePayload() }
        assertEquals(expected, snapshotEventAttributes.filterKeys { it in expected })

        assertTrue(span.end())
        val exportedEvents = spanExporter.exportedSpans.single().events
        assertEquals(expected, exportedEvents.filter { it.name in expected }.associate { it.name to it.attributes })
        assertEquals(
            listOf(
                "span_attribute" to AppliedLimitType.TruncateAttributes,
                "span_attribute_key" to AppliedLimitType.TruncateString,
                "span_attribute_value" to AppliedLimitType.TruncateString,
                "span_attribute" to AppliedLimitType.TruncateAttributes,
                "span_attribute_value" to AppliedLimitType.TruncateString,
                "span_attribute_value" to AppliedLimitType.TruncateString,
                "span_event" to AppliedLimitType.Drop,
            ),
            telemetryService.appliedLimits,
        )
    }

    private fun createInternalEmbraceSdkSpan() = embraceSpanFactory.create(createWrapperForInternalSpan())

    private fun createWrapperForInternalSpan(startTimeMs: Long? = null, parentContext: Context? = null) = OtelSpanStartArgs(
        name = EXPECTED_SPAN_NAME,
        type = EmbType.System.LowPower,
        internal = true,
        private = true,
        tracer = tracer,
        parentCtx = parentContext,
        startTimeMs = startTimeMs,
        openTelemetry = fakeOpenTelemetry(otelSdkMode),
    )

    private fun assertConversionCases(setter: EmbraceSdkSpan.(key: String, value: Any) -> Unit) {
        embraceSpan.start()
        attributeConversionCases.forEach { embraceSpan.setter(it.name, it.value) }

        val snapshot = checkNotNull(embraceSpan.snapshot())
        assertTrue(embraceSpan.end())
        val exportedSpan = spanExporter.exportedSpans.single()
        val finished = exportedSpan.toEmbracePayload()

        attributeConversionCases.forEach { case ->
            assertEquals("${case.name} in snapshot", listOf(case.embrace), snapshot.attributeData(case.name))
            assertEquals("${case.name} in finished span", listOf(case.embrace), finished.attributeData(case.name))
            assertEquals("${case.name} in exporter", case.otlp, exportedSpan.attributes[case.name])
        }
    }

    private fun Span.attributeData(key: String): List<String?> =
        checkNotNull(attributes).filter { it.key == key }.map { it.data }

    private fun EmbraceSdkSpan.assertSnapshot(
        expectedStartTimeMs: Long,
        expectedEndTimeMs: Long? = null,
        expectedType: EmbType = EmbType.Performance.Default,
        expectedStatus: Span.Status = Span.Status.Unset,
        eventCount: Int = 0,
        expectedEmbraceAttributes: Int = 1,
        expectedCustomAttributeCount: Int = 0,
        isPrivate: Boolean = false,
    ) {
        with(checkNotNull(snapshot())) {
            assertEquals(expectedStartTimeMs, startTimeNanos?.nanosToMillis())
            assertEquals(expectedEndTimeMs, endTimeNanos?.nanosToMillis())
            assertEquals(expectedStatus, status)
            assertEquals(eventCount, events?.size)
            assertTrue(hasEmbraceAttribute(expectedType))
            assertEquals(isPrivate, hasEmbraceAttribute(PrivateSpan))
            val attrs = checkNotNull(attributes)
            val embraceAttributeCount = attrs.filter { checkNotNull(it.key).startsWith("emb.") }.size
            val customAttributeCount = attrs.size - embraceAttributeCount
            assertEquals(expectedEmbraceAttributes, embraceAttributeCount)
            assertEquals(expectedCustomAttributeCount, customAttributeCount)
        }
    }

    private fun EmbraceSdkSpan.validateStoppedSpan() {
        assertFalse(end())
        assertNotNull(traceId)
        assertNotNull(spanId)
        assertFalse(isRecording)
        assertFalse(addEvent("eventName"))
        assertFalse(setAttribute("first", "value"))
        assertEquals(0, spanRepository.getActiveEmbraceSpans().size)
        assertEquals(1, spanRepository.getCompletedEmbraceSpans().size)
        assertTrue(updateNotified)
        assertEquals(stoppedSpanId, spanId)
    }

    /**
     * Rebuilds [embraceSpanFactory] around a [ConcurrentInternalTelemetryService] so drops recorded from many threads
     * can be counted exactly.
     */
    private fun useConcurrentTelemetryService(): ConcurrentInternalTelemetryService {
        val concurrentTelemetryService = ConcurrentInternalTelemetryService()
        embraceSpanFactory = EmbraceSpanFactoryImpl(
            openTelemetryClock = FakeOtelKotlinClock(fakeClock),
            spanRepository = spanRepository,
            dataValidator = DataValidator(telemetryService = concurrentTelemetryService),
            stopCallback = ::stopCallback,
            redactionFunction = ::redactionFunction,
            telemetryService = concurrentTelemetryService,
            errorHandler = FakeErrorHandler(),
        )
        return concurrentTelemetryService
    }

    private fun keptKey(writerIndex: Int) = "owned-kept-$writerIndex"

    private fun removedKey(writerIndex: Int) = "owned-removed-$writerIndex"

    private fun redactionFunction(key: String, value: String): String {
        return if (key == "password") {
            REDACTED_LABEL
        } else {
            value
        }
    }

    private fun throwsAfterFirstToString(): Any = object {
        private var calls = 0

        override fun toString(): String = if (++calls > 1) error("broken toString") else "value"
    }

    private fun stopCallback(spanId: String) {
        stoppedSpanId = spanId
    }

    private fun createSpan(tracer: Tracer): EmbraceSdkSpan = embraceSpanFactory.create(
        otelSpanStartArgs = OtelSpanStartArgs(
            name = EXPECTED_SPAN_NAME,
            type = EmbType.Performance.Default,
            internal = false,
            private = false,
            tracer = tracer,
            openTelemetry = fakeOpenTelemetry(otelSdkMode),
        ),
    )

    /**
     * A recording span that runs [onSetName] when it is named, which [EmbraceSdkSpan.start] does while holding the span's lock.
     */
    private class ControlledSpan(
        private val delegate: FakeSpan = FakeSpan(),
        private val onSetName: () -> Unit,
    ) : OtelSpan by delegate {
        override fun setName(name: String) {
            onSetName()
            delegate.setName(name)
        }
    }

    private class SingleSpanTracer(private val span: OtelSpan) : Tracer {
        override fun enabled(): Boolean = true

        override fun startSpan(
            name: String,
            parentContext: Context?,
            spanKind: SpanKind,
            startTimestamp: Long,
            spanType: String?,
            action: (SpanCreationAction.() -> Unit)?,
        ): OtelSpan = span
    }

    private class NestedException : RuntimeException("nested")

    private class BrokenNestedException : RuntimeException() {
        override val message: String get() = error("broken message")
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()

        private const val EXPECTED_SPAN_NAME = "test-span"
        private const val EXPECTED_EVENT_NAME = "fun event 🔥"
        private const val EXPECTED_ATTRIBUTE_NAME = "attribute-key"
        private const val EXPECTED_ATTRIBUTE_VALUE = "harharhar"
        private const val REDACTED_LABEL = "<redacted>"
        private const val THREAD_COUNT = 4
        private const val THREAD_JOIN_TIMEOUT_MS = 30_000L
        private const val CONCURRENT_THREAD_COUNT = 8
        private const val CONCURRENT_OPS_PER_THREAD = 500
        private const val RACY_KEY = "racy-key"
        private const val RACY_VALUE = "racy-value"
        private val OWNED_VALUE_PATTERN = Regex("(value|final)-\\d+")
    }
}
