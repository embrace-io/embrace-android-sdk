package io.embrace.android.embracesdk.testcases

import io.embrace.android.embracesdk.assertions.assertEmbraceSpanData
import io.embrace.android.embracesdk.assertions.withSortedAttributes
import io.embrace.android.embracesdk.config.SdkConfig
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.impl.EmbSpan
import io.embrace.android.embracesdk.internal.otel.sdk.id.OtelIds
import io.embrace.android.embracesdk.internal.otel.sdk.toEmbracePayload
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.spans.ErrorCode
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.getTracer
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import io.opentelemetry.kotlin.semconv.UserAttributes
import io.opentelemetry.kotlin.tracing.StatusData
import io.opentelemetry.kotlin.tracing.Tracer
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.recordException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import io.opentelemetry.kotlin.tracing.Span as OtelSpan

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class ExternalTracerTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    private lateinit var spanExporter: FakeSpanExporter
    private lateinit var embOpenTelemetry: OpenTelemetry
    private lateinit var embTracer: Tracer

    @Before
    fun setup() {
        spanExporter = FakeSpanExporter()
    }

    @Test
    fun `record a span with getTracer`() {
        testRule.runTest(
            sdkConfig = {
                setupExporter()
            },
            testCaseAction = {
                initializeTracer()
            },
            assertAction = {
                val span = embTracer.startSpan("test")
                assertTrue(span.isRecording())
            }
        )
    }

    @Test
    fun `span created with external tracer works correctly`() {
        var startTimeMs: Long? = null
        var endTimeMs: Long? = null
        var childEndTimeMs: Long? = null
        var stacktrace: String? = null
        var trackStartMs: Long = -1L

        testRule.runTest(
            sdkConfig = {
                setupExporter()
            },
            testCaseAction = {
                embOpenTelemetry = embrace.getOpenTelemetry()
                initializeTracer()
                recordSession {
                    trackStartMs = clock.now()
                    embrace.trackExperiment(id = "checkout-flow", variant = "variant-a", startedAtMs = trackStartMs)
                    val span = embTracer.startSpan("external-span")
                    startTimeMs = clock.now()
                    val parentContext = OtelSpan.storeInContext(Context.root(), span)
                    val childSpan = embTracer.startSpan("child-span", parentContext)
                    childSpan.setStatus(StatusData.Error("oh no"))
                    val exception = RuntimeException("bah")
                    childSpan.recordException(exception) {
                        setStringAttribute("bad", "yes")
                    }
                    stacktrace = exception.stackTraceToString()
                    childEndTimeMs = clock.tick()
                    childSpan.end()

                    val embraceSpan = checkNotNull(embrace.startSpan("another-root"))
                    embraceSpan.end()
                    embTracer.startSpan("no-parent").end()

                    span.setLongAttribute("failures", 1L)
                    span.setStringAttribute(EmbCommonAttributes.EMB_EXPERIMENTS, "spoof")
                    endTimeMs = clock.tick()
                    span.end()
                    embTracer.startSpan("another-parent-with-tracer").end()
                    embTracer.startSpan("set-parent-explicitly", parentContext).end()
                }
            },
            assertAction = {
                val sessionMessage = getSingleSessionEnvelope()
                val spans = checkNotNull(sessionMessage.data.spans)
                val recordedSpans = spans.associateBy { it.name }
                val parent = checkNotNull(recordedSpans["external-span"])
                val child = checkNotNull(recordedSpans["child-span"])
                val embraceSpan = checkNotNull(recordedSpans["another-root"])
                val noParent = checkNotNull(recordedSpans["no-parent"])
                val anotherTracerSpan = checkNotNull(recordedSpans["another-parent-with-tracer"])
                val setParentExplicitly = checkNotNull(recordedSpans["set-parent-explicitly"])
                assertEquals(parent.traceId, child.traceId)
                assertEquals(parent.traceId, setParentExplicitly.traceId)
                assertNotEquals(parent.traceId, embraceSpan.traceId)
                assertNotEquals(parent.traceId, anotherTracerSpan.traceId)
                assertNotEquals(parent.traceId, noParent.traceId)

                // the experiments attribute cannot be set via the OTel API
                assertNull(parent.attributes?.singleOrNull { it.key == EmbCommonAttributes.EMB_EXPERIMENTS })

                // but the SDK-written value on the session span reaches the customer span exporter
                val exportedSessionSpan = spanExporter.exportedSpans.single { it.name == "emb-session" }
                assertEquals(
                    "e:checkout-flow:variant-a:$trackStartMs",
                    exportedSessionSpan.attributes[EmbCommonAttributes.EMB_EXPERIMENTS],
                )
                assertEmbraceSpanData(
                    span = parent,
                    expectedStartTimeMs = checkNotNull(startTimeMs),
                    expectedEndTimeMs = checkNotNull(endTimeMs),
                    expectedParentId = OtelIds.INVALID_SPAN_ID,
                    expectedCustomAttributes = mapOf("failures" to "1")
                )
                assertEmbraceSpanData(
                    span = child,
                    expectedStartTimeMs = checkNotNull(startTimeMs),
                    expectedEndTimeMs = checkNotNull(childEndTimeMs),
                    expectedParentId = checkNotNull(parent.spanId),
                    expectedStatus = Span.Status.Error,
                    expectedErrorCode = ErrorCode.Failure,
                    expectedEvents = listOf(
                        SpanEvent(
                            name = "exception",
                            timestampNanos = checkNotNull(startTimeMs?.millisToNanos()),
                            attributes = listOf(
                                Attribute("bad", "yes"),
                                Attribute(
                                    ExceptionAttributes.EXCEPTION_TYPE,
                                    checkNotNull(RuntimeException::class.java.canonicalName)
                                ),
                                Attribute(ExceptionAttributes.EXCEPTION_MESSAGE, "bah"),
                                Attribute(ExceptionAttributes.EXCEPTION_STACKTRACE, stacktrace)
                            )
                        )
                    )
                )

                val exportedSpan: SpanData = spanExporter.exportedSpans.single { it.name == "external-span" }
                assertEquals(parent.withSortedAttributes(), exportedSpan.toEmbracePayload().withSortedAttributes())
                with(exportedSpan.instrumentationScopeInfo) {
                    assertEquals("external-tracer", name)
                    assertNull(schemaUrl)
                }
            }
        )
    }

    @Test
    fun `span with explicit parent`() {
        testRule.runTest(
            sdkConfig = {
                setupExporter()
            },
            testCaseAction = {
                initializeTracer()
                embOpenTelemetry = embrace.getOpenTelemetry()
                recordSession {
                    val parentSpan = embTracer.startSpan("external-span")
                    val parentContext = OtelSpan.storeInContext(Context.root(), parentSpan)
                    embTracer.startSpan("set-parent-explicitly", parentContext).end()
                    parentSpan.end()
                }
            },
            assertAction = {
                val sessionMessage = getSingleSessionEnvelope()
                val spans = checkNotNull(sessionMessage.data.spans)
                val recordedSpans = spans.associateBy { it.name }
                val parent = checkNotNull(recordedSpans["external-span"])
                val setParentExplicitly = checkNotNull(recordedSpans["set-parent-explicitly"])
                assertEquals(parent.traceId, setParentExplicitly.traceId)
            }
        )
    }


    @Test
    fun `span record exception`() {
        var stacktrace: String? = null
        var startTimeMs: Long? = null
        var endTimeMs: Long? = null

        testRule.runTest(
            sdkConfig = {
                setupExporter()
            },
            testCaseAction = {
                initializeTracer()
                recordSession {
                    startTimeMs = clock.now()
                    val span = embTracer.startSpan("exc-span")
                    val exception = RuntimeException("bah")
                    stacktrace = exception.stackTraceToString()
                    span.recordException(exception) {
                        setStringAttribute("bad", "yes")
                    }
                    span.end()
                    endTimeMs = clock.now()
                }
            },
            assertAction = {
                val sessionMessage = getSingleSessionEnvelope()
                val spans = checkNotNull(sessionMessage.data.spans)
                val recordedSpans = spans.associateBy { it.name }
                val span = checkNotNull(recordedSpans["exc-span"])
                assertEmbraceSpanData(
                    span = span,
                    expectedStartTimeMs = checkNotNull(startTimeMs),
                    expectedEndTimeMs = checkNotNull(endTimeMs),
                    expectedParentId = OtelIds.INVALID_SPAN_ID,
                    expectedEvents = listOf(
                        SpanEvent(
                            name = "exception",
                            timestampNanos = checkNotNull(startTimeMs).millisToNanos(),
                            attributes = listOf(
                                Attribute("bad", "yes"),
                                Attribute(
                                    ExceptionAttributes.EXCEPTION_TYPE,
                                    checkNotNull(RuntimeException::class.java.canonicalName)
                                ),
                                Attribute(ExceptionAttributes.EXCEPTION_MESSAGE, "bah"),
                                Attribute(ExceptionAttributes.EXCEPTION_STACKTRACE, stacktrace)
                            )
                        )
                    )
                )
            }
        )
    }


    @Test
    fun `user id on exported span reflects the value at span start`() {
        testRule.runTest(
            sdkConfig = {
                setupExporter()
            },
            testCaseAction = {
                initializeTracer()
                recordSession {
                    embTracer.startSpan("no-user-span").end()
                    embrace.userIdentifier = "user-abc"
                    val ongoingSpan = embTracer.startSpan("ongoing-span")
                    embTracer.startSpan("user-span").end()
                    embrace.userIdentifier = "user-xyz"
                    embTracer.startSpan("changed-user-span").end()
                    ongoingSpan.end()
                    embrace.userIdentifier = null
                    embTracer.startSpan("cleared-user-span").end()
                }
            },
            assertAction = {
                val spans = spanExporter.exportedSpans.associateBy { it.name }
                assertNull(checkNotNull(spans["no-user-span"]).attributes[UserAttributes.USER_ID])
                assertEquals("user-abc", checkNotNull(spans["user-span"]).attributes[UserAttributes.USER_ID])
                assertEquals("user-abc", checkNotNull(spans["ongoing-span"]).attributes[UserAttributes.USER_ID])
                assertEquals("user-xyz", checkNotNull(spans["changed-user-span"]).attributes[UserAttributes.USER_ID])
                assertNull(checkNotNull(spans["cleared-user-span"]).attributes[UserAttributes.USER_ID])
            }
        )
    }

    @Test
    fun `persisted user id is on the initial session span`() {
        testRule.runTest(
            setupAction = {
                seedPersistedSdkState {
                    userId = "persisted-user"
                }
            },
            sdkConfig = {
                setupExporter()
            },
            testCaseAction = {
                recordSession()
            },
            assertAction = {
                val sessionSpans = spanExporter.exportedSpans.filter { it.name == "emb-session" }
                assertTrue(sessionSpans.isNotEmpty())
                sessionSpans.forEach {
                    assertEquals("persisted-user", it.attributes[UserAttributes.USER_ID])
                }
            }
        )
    }

    @Test
    fun `event and link attributes can be read back from the span`() {
        var span: EmbSpan? = null
        var linkedSpanId: String? = null

        testRule.runTest(
            sdkConfig = {
                setupExporter()
            },
            testCaseAction = {
                initializeTracer()
                recordSession {
                    val linkedSpan = embTracer.startSpan("linked-span")
                    linkedSpanId = linkedSpan.spanContext.spanId
                    val attrSpan = embTracer.startSpan("attr-span") as EmbSpan
                    attrSpan.addEvent("my-event") {
                        setStringAttribute("event-key", "event-value")
                        setLongAttribute("event-count", 3L)
                    }
                    attrSpan.addLink(linkedSpan.spanContext) {
                        setBooleanAttribute("link-flag", true)
                    }
                    span = attrSpan
                    linkedSpan.end()
                    attrSpan.end()
                }
            },
            assertAction = {
                // a stopped span releases its retained event/link data, so read it back from the
                // exported session payload rather than the live span
                checkNotNull(span)
                val sessionMessage = getSingleSessionEnvelope()
                val recorded = checkNotNull(sessionMessage.data.spans?.singleOrNull { it.name == "attr-span" })

                // all attribute values are stringified when written, so they read back as strings
                with(checkNotNull(recorded.events).single { it.name == "my-event" }) {
                    assertEquals(2, attributes?.size)
                    assertEquals("event-value", attributes?.single { it.key == "event-key" }?.data)
                    assertEquals("3", attributes?.single { it.key == "event-count" }?.data)
                }

                with(checkNotNull(recorded.links).single { it.spanId == linkedSpanId }) {
                    assertEquals(1, attributes?.size)
                    assertEquals("true", attributes?.single { it.key == "link-flag" }?.data)
                }
            }
        )
    }

    @Test
    fun `spans from the OpenTelemetry API take the custom limits, cut a long stacktrace by line and keep 10 event attributes in hash order`() {
        val exception = RuntimeException("m".repeat(1025)).apply {
            stackTrace = Array(200) { StackTraceElement("c".repeat(200), "method", "File.kt", it) }
        }
        val stacktrace = exception.stackTraceToString()
        val expectedName = "n".repeat(125) + "..."
        val expectedAttributes = mapOf("o".repeat(125) + "..." to "long-key", "long-value" to "w".repeat(1021) + "...") +
            (0 until 98).associate { "key$it" to "value" }
        val allEventKeys = (0 until 15).map { "event-key$it" }
        val expectedEvents = mapOf(
            "exception" to mapOf(
                ExceptionAttributes.EXCEPTION_STACKTRACE to stacktrace.substring(0, stacktrace.lastIndexOf('\n', 32768)),
                ExceptionAttributes.EXCEPTION_MESSAGE to "m".repeat(1021) + "...",
                ExceptionAttributes.EXCEPTION_TYPE to "java.lang.RuntimeException",
            ) + (0 until 7).associate { "caller$it" to "value" },
        )
        testRule.runTest(
            sdkConfig = {
                setupExporter()
            },
            testCaseAction = {
                initializeTracer()
                recordSession {
                    val span = embTracer.startSpan("n".repeat(129))
                    span.setStringAttribute("o".repeat(129), "long-key")
                    span.setStringAttribute("long-value", "w".repeat(1025))
                    repeat(99) { span.setStringAttribute("key$it", "value") }
                    span.addEvent("event") {
                        allEventKeys.forEach { setStringAttribute(it, "value") }
                    }
                    span.recordException(exception) {
                        repeat(7) { setStringAttribute("caller$it", "value") }
                    }
                    span.end()
                }
            },
            assertAction = {
                assertTrue(stacktrace.length > 32768)
                val recorded = checkNotNull(getSingleSessionEnvelope().data.spans).single { it.name == expectedName }
                val attributes = checkNotNull(recorded.attributes).associate { it.key to it.data }
                assertEquals(expectedAttributes, attributes.filterKeys { checkNotNull(it).startsWith("emb.").not() })
                val events = checkNotNull(recorded.events).associate { event ->
                    event.name to checkNotNull(event.attributes).associate { it.key to it.data }
                }
                assertEquals(expectedEvents, events.filterKeys { it == "exception" })
                // 10 of the 15 are kept, but not the first 10 set: the attribute container hands them over in hash order
                val eventKeys = checkNotNull(events["event"]).keys
                assertEquals(10, eventKeys.size)
                assertTrue(allEventKeys.containsAll(eventKeys))
                assertNotEquals(allEventKeys.take(10).toSet(), eventKeys)

                val exported = spanExporter.exportedSpans.single { it.name == expectedName }
                assertEquals(expectedAttributes, exported.attributes.filterKeys { !it.startsWith("emb.") })
                val exportedEvents = exported.events.associate { it.name to it.attributes }
                assertEquals(expectedEvents, exportedEvents.filterKeys { it == "exception" })
                assertEquals(eventKeys, checkNotNull(exportedEvents["event"]).keys)
            }
        )
    }

    @Test
    fun `tracer obtained before SDK start binds to SDK once started`() {
        testRule.runTest(
            preSdkStartAction = {
                embTracer = embrace.getOpenTelemetry().getTracer("test-tracer")
                val span = embTracer.startSpan("test-span")
                assertFalse(span.isRecording())
                span.end()
            },
            testCaseAction = {},
            assertAction = {
                assertTrue(embTracer.startSpan("test-span").isRecording())
            }
        )
    }

    private fun SdkConfig.setupExporter() {
        otel {
            addSpanExporter(spanExporter)
        }
    }

    private fun EmbraceActionInterface.initializeTracer() {
        embTracer = embrace.getOpenTelemetry().getTracer("external-tracer")
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
