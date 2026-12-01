package io.embrace.android.embracesdk.internal.otel.impl

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.fakeOpenTelemetry
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.ErrorCodeAttribute
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.config.instrumented.InstrumentedConfigImpl
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.otel.createSdkOtelInstance
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.hasEmbraceAttribute
import io.embrace.android.embracesdk.internal.otel.sdk.loadOtelSdkFactories
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanFactoryImpl
import io.embrace.android.embracesdk.internal.otel.spans.OtelSpanStartArgs
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.otel.spans.toOtelSpanContext
import io.opentelemetry.kotlin.Clock
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.getTracer
import io.opentelemetry.kotlin.tracing.SpanKind
import io.opentelemetry.kotlin.tracing.StatusData
import io.opentelemetry.kotlin.tracing.recordException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.lang.reflect.Proxy

@RunWith(Parameterized::class)
internal class EmbSpanTest(
    private val otelSdkMode: OtelSdkMode,
) {

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
    private lateinit var fakeClock: FakeClock
    private lateinit var openTelemetryClock: Clock
    private lateinit var fakeEmbraceSpan: FakeEmbraceSdkSpan
    private lateinit var embSpan: EmbSpan

    @Before
    fun setup() {
        fakeClock = FakeClock()
        openTelemetryClock = FakeOtelKotlinClock(fakeClock)
        fakeEmbraceSpan = FakeEmbraceSdkSpan.started(clock = fakeClock)
        embSpan = EmbSpan(
            impl = fakeEmbraceSpan,
            clock = openTelemetryClock,
            errorHandler = FakeErrorHandler(),
        )
    }

    @Test
    fun `validate started and stopped span`() {
        assertNotNull(embSpan.spanContext)
        assertTrue(embSpan.isRecording())
        with(fakeEmbraceSpan) {
            assertEquals(fakeClock.now(), spanStartTimeMs)
            assertNull(spanEndTimeMs)
        }
        val stopTime = fakeClock.tick()
        embSpan.end()
        assertFalse(embSpan.isRecording())
        with(fakeEmbraceSpan) {
            assertEquals(stopTime, spanEndTimeMs)
        }
    }

    @Test
    fun `specific end time used`() {
        with(embSpan) {
            fakeClock.tickSecond()
            val stopTime = fakeClock.now()
            end(stopTime.millisToNanos())
            assertFalse(isRecording())
            assertEquals(stopTime.millisToNanos(), fakeEmbraceSpan.snapshot()?.endTimeNanos)
        }
    }

    @Test
    fun `set error status before end`() {
        with(embSpan) {
            setStatus(StatusData.Error("error"))
            end()
        }
        with(fakeEmbraceSpan) {
            assertTrue(status is StatusData.Error)
            assertTrue(attributes.hasEmbraceAttribute(ErrorCodeAttribute.Failure))
        }
    }

    @Test
    fun `status can only be set on a span that is recording`() {
        with(embSpan) {
            end()
            setStatus(StatusData.Error("error"))
            end()
        }

        with(fakeEmbraceSpan) {
            assertEquals(status, StatusData.Unset)
            assertFalse(attributes.hasEmbraceAttribute(ErrorCodeAttribute.Failure))
        }
    }

    @Test
    fun `check adding events`() {
        val event1Time = openTelemetryClock.now()
        embSpan.addEvent("event1")
        fakeClock.tick(1)
        val event2Time = openTelemetryClock.now()
        embSpan.addEvent("event2") {
            setBooleanAttribute("boolean", true)
            setLongAttribute("integer", 1)
            setLongAttribute("long", 2L)
            setDoubleAttribute("double", 3.0)
            setStringAttribute("string", "value")
            setBooleanListAttribute("booleanArray", listOf(true, false))
            setLongListAttribute("integerArray", listOf(1, 2))
            setLongListAttribute("longArray", listOf(2L, 3L))
            setDoubleListAttribute("doubleArray", listOf(3.0, 4.0))
            setStringListAttribute("stringArray", listOf("value", "vee"))
        }
        with(checkNotNull(fakeEmbraceSpan.events)) {
            assertEquals(2, size)
            with(first()) {
                assertEquals("event1", name)
                assertEquals(event1Time, timestampNanos)
                assertEquals(0, attributes.size)
            }

            with(last()) {
                assertEquals("event2", name)
                assertEquals(event2Time, timestampNanos)
                assertEquals(
                    mapOf(
                        "boolean" to true,
                        "integer" to 1L,
                        "long" to 2L,
                        "double" to 3.0,
                        "string" to "value",
                        "booleanArray" to listOf(true, false),
                        "integerArray" to listOf(1L, 2L),
                        "longArray" to listOf(2L, 3L),
                        "doubleArray" to listOf(3.0, 4.0),
                        "stringArray" to listOf("value", "vee"),
                    ),
                    attributes,
                )
            }
        }
    }

    @Test
    fun `event attributes over the limit are truncated to the max event attribute count`() {
        val dataValidator = DataValidator(telemetryService = FakeInternalTelemetryService())
        val tracer = createSdkOtelInstance(
            useKotlinSdk = otelSdkMode.useKotlinSdk,
            sdkFactories = loadOtelSdkFactories(FakeErrorHandler()),
            tracerProvider = {
                export { FakeSpanProcessor() }
            },
            clock = openTelemetryClock,
        ).getTracer("test-tracer")
        val realSpan = EmbraceSpanFactoryImpl(
            openTelemetryClock = openTelemetryClock,
            spanRepository = SpanRepository(FakeErrorHandler()),
            dataValidator = dataValidator,
            telemetryService = FakeInternalTelemetryService(),
            errorHandler = FakeErrorHandler(),
        ).create(
            OtelSpanStartArgs(
                name = "test-span",
                type = EmbType.Performance.Default,
                internal = false,
                private = false,
                tracer = tracer,
                openTelemetry = fakeOpenTelemetry(otelSdkMode),
            ),
        )
        assertTrue(realSpan.start())
        val realEmbSpan = EmbSpan(
            impl = realSpan,
            clock = openTelemetryClock,
            errorHandler = FakeErrorHandler(),
        )
        val max = dataValidator.otelLimitsConfig.getMaxEventAttributeCount()

        realEmbSpan.addEvent("event") {
            repeat(max + 5) {
                setLongAttribute("key$it", it.toLong())
            }
        }

        val attributes = checkNotNull(realSpan.events().single().attributes)
        assertEquals(max, attributes.size)
        attributes.forEach {
            assertEquals(checkNotNull(it.key).removePrefix("key"), it.data)
        }
    }

    @Test
    fun `span name update`() {
        with(embSpan) {
            setName("new-name")
            assertEquals("new-name", fakeEmbraceSpan.name)
        }
    }

    @Test
    fun `recording exceptions as span events`() {
        val firstExceptionTime = openTelemetryClock.now()
        embSpan.recordException(IllegalStateException()) {}
        val secondExceptionTime = openTelemetryClock.now()
        embSpan.recordException(RuntimeException()) {
            setStringAttribute("myKey", "myValue")
        }

        with(checkNotNull(fakeEmbraceSpan.events)) {
            assertEquals(2, size)
            val expectedName = InstrumentedConfigImpl.otelLimits.getExceptionEventName()
            with(first()) {
                assertEquals(expectedName, name)
                assertEquals(firstExceptionTime, timestampNanos)
                assertEquals(2, attributes.size)
            }

            with(last()) {
                assertEquals(expectedName, name)
                assertEquals(secondExceptionTime, timestampNanos)
                assertEquals(3, attributes.size)
            }
        }
    }

    @Test
    fun `check adding and removing custom attributes`() {
        val attributesCount = fakeEmbraceSpan.attributes.size
        with(embSpan) {
            setBooleanAttribute("boolean", true)
            setLongAttribute("integer", 1)
            setLongAttribute("long", 2L)
            setDoubleAttribute("double", 3.0)
            setStringAttribute("string", "value")
            setBooleanListAttribute("booleanArray", listOf(true, false))
            setLongListAttribute("integerArray", listOf(1, 2))
            setLongListAttribute("longArray", listOf(2L, 3L))
            setDoubleListAttribute("doubleArray", listOf(3.0, 4.0))
            setStringListAttribute("stringArray", listOf("value", "vee"))
        }

        assertEquals(attributesCount + 10, fakeEmbraceSpan.attributes.size)
    }

    @Test
    fun `add span link`() {
        with(embSpan) {
            val linkedSpanContext = checkNotNull(FakeEmbraceSdkSpan.started().spanContext).toOtelSpanContext()
            addLink(linkedSpanContext) {
                setBooleanAttribute("boolean", true)
            }
            with(fakeEmbraceSpan.links.single()) {
                assertEquals(linkedSpanContext.spanId, spanContext.spanId)
                assertEquals(1, attributes.size)
                assertEquals(true, attributes["boolean"])
            }
        }
    }

    @Test
    fun `attribute values are passed through unchanged`() {
        val bytes = byteArrayOf(1, 2)
        with(embSpan) {
            setDoubleAttribute("double", 1.0)
            setAnyValueAttribute("any", AnyValue.LongValue(3L))
            addEvent("event") {
                setAnyValueAttribute("any", AnyValue.StringValue("wrapped"))
                setByteArrayAttribute("bytes", bytes)
            }
            addLink(checkNotNull(FakeEmbraceSdkSpan.started().spanContext).toOtelSpanContext()) {
                setAnyValueAttribute("any", AnyValue.BoolValue(true))
                setByteArrayAttribute("bytes", bytes)
            }
        }
        assertEquals(1.0, fakeEmbraceSpan.attributes["double"])
        assertEquals(AnyValue.LongValue(3L), fakeEmbraceSpan.attributes["any"])
        assertEquals(mapOf("any" to AnyValue.StringValue("wrapped"), "bytes" to bytes), fakeEmbraceSpan.events.single().attributes)
        assertEquals(mapOf("any" to AnyValue.BoolValue(true), "bytes" to bytes), fakeEmbraceSpan.links.single().attributes)
    }

    @Test
    fun `exceptions from the delegate span do not propagate`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val throwingSpan = Proxy.newProxyInstance(
            EmbraceSdkSpan::class.java.classLoader,
            arrayOf(EmbraceSdkSpan::class.java),
        ) { _, _, _ -> error("boom") } as EmbraceSdkSpan
        val span = EmbSpan(impl = throwingSpan, clock = openTelemetryClock, errorHandler = errorHandler)

        with(span) {
            setStringAttribute("string", "value")
            setStringListAttribute("strings", listOf("value"))
            setLongAttribute("long", 1L)
            setLongListAttribute("longs", listOf(1L))
            setDoubleAttribute("double", 1.0)
            setDoubleListAttribute("doubles", listOf(1.0))
            setBooleanAttribute("boolean", true)
            setBooleanListAttribute("booleans", listOf(true))
            setByteArrayAttribute("bytes", byteArrayOf(1))
            setAnyValueAttribute("any", AnyValue.LongValue(1L))
            addEvent("event")
            addLink(checkNotNull(FakeEmbraceSdkSpan.started().spanContext).toOtelSpanContext())
            setName("name")
            setStatus(StatusData.Error("error"))
            end()
            end(1L)
            assertFalse(spanContext.isValid)
            assertFalse(parent.isValid)
            assertFalse(isRecording())
            assertEquals(emptyMap<String, Any>(), attributes)
            assertEquals("", name)
            assertEquals(SpanKind.INTERNAL, spanKind)
            assertEquals(0L, startTimestamp)
            assertEquals(StatusData.Unset, status)
            assertEquals(emptyList<Any>(), events)
            assertEquals(emptyList<Any>(), links)
        }
        assertTrue(errorHandler.sdkErrorMessages.all { it.msg == SdkErrorType.SpanOperationFail.toString() })
        assertTrue(errorHandler.sdkErrorMessages.isNotEmpty())
    }

    @Test
    fun `exceptions from caller attribute lambdas propagate`() {
        val exc = IllegalStateException("app")
        val thrown = runCatching { embSpan.addEvent("event") { throw exc } }.exceptionOrNull()
        assertTrue(thrown === exc)
        assertTrue(fakeEmbraceSpan.events.isEmpty())
    }

    @Test
    fun `mutating a list after setting it does not change the span`() {
        val strings = mutableListOf("a")
        val longs = mutableListOf(1L)
        val doubles = mutableListOf(1.0)
        val booleans = mutableListOf(true)
        val eventStrings = mutableListOf("b")
        with(embSpan) {
            setStringListAttribute("strings", strings)
            setLongListAttribute("longs", longs)
            setDoubleListAttribute("doubles", doubles)
            setBooleanListAttribute("booleans", booleans)
            addEvent("event") {
                setStringListAttribute("strings", eventStrings)
            }
        }
        strings.add("x")
        longs.add(2L)
        doubles.add(2.0)
        booleans.add(false)
        eventStrings.add("y")

        with(fakeEmbraceSpan) {
            assertEquals(listOf("a"), attributes["strings"])
            assertEquals(listOf(1L), attributes["longs"])
            assertEquals(listOf(1.0), attributes["doubles"])
            assertEquals(listOf(true), attributes["booleans"])
            assertEquals(listOf("b"), events.single().attributes["strings"])
        }
    }
}
