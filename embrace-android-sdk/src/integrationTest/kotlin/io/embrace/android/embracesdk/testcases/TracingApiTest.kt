@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.testcases

import io.embrace.android.embracesdk.assertions.assertEmbraceSpanData
import io.embrace.android.embracesdk.assertions.assertSdkInitSectionDurationsRecorded
import io.embrace.android.embracesdk.assertions.assertIsTypePerformance
import io.embrace.android.embracesdk.assertions.findCustomLinks
import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.assertions.getUserSessionId
import io.embrace.android.embracesdk.assertions.getSessionPartId
import io.embrace.android.embracesdk.assertions.hasLinkToEmbraceSpan
import io.embrace.android.embracesdk.assertions.isLinkedToSpanContext
import io.embrace.android.embracesdk.assertions.validateLinkToSpan
import io.embrace.android.embracesdk.assertions.validateLinkToSpanContext
import io.embrace.android.embracesdk.concurrency.SingleThreadTestScheduledExecutor
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fixtures.TOO_LONG_ATTRIBUTE_KEY
import io.embrace.android.embracesdk.fixtures.TOO_LONG_ATTRIBUTE_VALUE
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.LinkType
import io.embrace.android.embracesdk.internal.arch.stacktrace.compatThreadId
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.id.OtelIds
import io.embrace.android.embracesdk.internal.otel.spans.NoopEmbraceSdkSpan
import io.embrace.android.embracesdk.internal.otel.spans.toEmbraceSpanContext
import io.embrace.android.embracesdk.internal.otel.spans.toOtelSpanContext
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.toEmbracePayload
import io.embrace.android.embracesdk.semconv.EmbAppAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.spans.EmbraceSpanEvent
import io.embrace.android.embracesdk.spans.ErrorCode
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import io.embrace.android.embracesdk.testframework.assertions.assertSessionIds
import io.opentelemetry.kotlin.aliases.OtelJavaContext
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class TracingApiTest(
    private val otelSdkMode: OtelSdkMode,
) {
    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    private val results = mutableListOf<String>()
    private lateinit var executor: SingleThreadTestScheduledExecutor

    @Before
    fun setup() {
        executor = SingleThreadTestScheduledExecutor()
        results.clear()
    }

    @Test
    @Suppress("DEPRECATION")
    fun `check spans logged in the right session when service is initialized after a session starts`() {
        var testStartTimeMs: Long = -1
        var sessionStartTimeMs: Long = -1
        var sessionEndTimeMs: Long = -1
        val spanExporter = FakeSpanExporter()

        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(bgActivityCapture = true)),
            preSdkStartAction = {
                clock.tick(100L)
            },
            sdkConfig = {
                otel {
                    addSpanExporter(spanExporter)
                }
            },
            testCaseAction = {
                results.add(
                    "\nSpans exported before session starts: ${
                        spanExporter.exportedSpans.toList().map { it.name }
                    }"
                )
                val sessionTimeStamps = recordSession {
                    val parentSpan = checkNotNull(embrace.createSpan(name = "test-trace-root"))
                    assertTrue(parentSpan.start(startTimeMs = clock.now() + 1L))
                    assertTrue(parentSpan.setAttribute("oMg", "OmG"))
                    assertSame(parentSpan, embrace.getSpan(checkNotNull(parentSpan.spanId)))
                    assertTrue(embrace.recordSpan(name = "record-span-span", parent = parentSpan) {
                        clock.tick(100L)
                        parentSpan.addEvent("parent event")
                        parentSpan.addEvent(
                            name = "parent event with attributes and bad input time",
                            timestampMs = clock.now().millisToNanos(),
                            attributes = mapOf("key" to 1.5)
                        )
                        true
                    })
                    val failedOpStartTimeMs = embrace.getSdkCurrentTimeMs()
                    clock.tick(200L)
                    parentSpan.addEvent(name = "delayed event", timestampMs = clock.now() - 50L, emptyMap())
                    val failedOpEndTimeMs = embrace.getSdkCurrentTimeMs()

                    assertTrue(parentSpan.end())

                    val attributes = mapOf(
                        Pair(TOO_LONG_ATTRIBUTE_KEY, "value"),
                        Pair("test-attr", false),
                        Pair("myKey", TOO_LONG_ATTRIBUTE_VALUE)
                    )

                    val events = listOf(
                        checkNotNull(
                            EmbraceSpanEvent.create(
                                name = "failure time",
                                timestampMs = failedOpEndTimeMs,
                                attributes = mapOf(
                                    Pair("retry", 1)
                                )
                            )
                        )
                    )
                    assertTrue(
                        embrace.recordCompletedSpan(
                            name = "completed-span",
                            startTimeMs = failedOpStartTimeMs.millisToNanos(),
                            endTimeMs = failedOpEndTimeMs.millisToNanos(),
                            errorCode = ErrorCode.Failure,
                            parent = parentSpan,
                            attributes = attributes,
                            events = events
                        )
                    )
                    val bonusSpan = checkNotNull(embrace.startSpan(name = "bonus-span", parent = parentSpan))
                    val bonusSpan2 = checkNotNull(
                        embrace.startSpan(
                            name = "bonus-span-2",
                            parent = parentSpan,
                            startTimeMs = clock.now() + 10L
                        )
                    )
                    assertTrue(bonusSpan.end(endTimeMs = clock.now() + 1))
                    clock.tick(300L)
                    assertTrue(bonusSpan2.end())
                    val unendingSpan = checkNotNull(embrace.startSpan("unending-span"))
                    clock.tick(100L)
                    unendingSpan.setAttribute("unending-key", 42L)
                    unendingSpan.addEvent("unending-event")
                    results.add(
                        "\nSpans exported before ending startup: ${
                            spanExporter.exportedSpans.toList().map { it.name }
                        }"
                    )
                }

                sessionStartTimeMs = sessionTimeStamps.startTimeMs
                testStartTimeMs = sessionTimeStamps.actionTimeMs
                sessionEndTimeMs = sessionTimeStamps.endTimeMs
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                results.add(
                    "\nSpans exported after session ends: ${
                        spanExporter.exportedSpans.toList().map { it.name }
                    }"
                )
                val allSpans = getSdkInitSpanFromBackgroundActivity() +
                    checkNotNull(session.data.spans) +
                    testRule.services.spanRepository.completedOtelSpans()

                val spansMap = allSpans.associateBy { it.name }
                val sessionPartSpan = checkNotNull(spansMap["emb-session"])
                val traceRootSpan = checkNotNull(spansMap["test-trace-root"])

                results.add("\nAll spans to validate: ${allSpans.map { it.name }}")
                results.add(
                    "\nSpans exported before validation: ${
                        spanExporter.exportedSpans.toList().map { it.name }
                    }"
                )
                val expectedSpanName = listOf(
                    "emb-sdk-init",
                    "test-trace-root",
                    "record-span-span",
                    "completed-span",
                    "emb-session",
                    "bonus-span",
                    "bonus-span-2",
                )
                expectedSpanName.forEach {
                    checkNotNull(spansMap[it]) { "$it not found: $results" }
                }

                val sdkInitSpan = checkNotNull(spansMap["emb-sdk-init"])
                assertEquals(
                    "1",
                    sdkInitSpan.attributes?.findAttributeValue(EmbAppAttributes.EMB_APP_VERSION_STARTUP_COUNTER)
                )

                sdkInitSpan.attributes.assertSdkInitSectionDurationsRecorded()

                assertEmbraceSpanData(
                    span = traceRootSpan,
                    expectedStartTimeMs = testStartTimeMs + 1,
                    expectedEndTimeMs = testStartTimeMs + 300,
                    expectedParentId = OtelIds.INVALID_SPAN_ID,
                    expectedCustomAttributes = mapOf(Pair("oMg", "OmG")),
                    expectedEvents = listOf(
                        SpanEvent(
                            name = "parent event",
                            timestampNanos = (testStartTimeMs + 100).millisToNanos(),
                            attributes = emptyList()
                        ),
                        SpanEvent(
                            name = "parent event with attributes and bad input time",
                            timestampNanos = (testStartTimeMs + 100).millisToNanos(),
                            attributes = listOf(Attribute("key", "1.5"))
                        ),
                        SpanEvent(
                            name = "delayed event",
                            timestampNanos = (testStartTimeMs + 250).millisToNanos(),
                            attributes = emptyList()
                        ),
                    ),
                    expectedUserSessionId = session.getUserSessionId()
                )
                val expectedParentId = traceRootSpan.spanId
                assertEmbraceSpanData(
                    span = spansMap["record-span-span"],
                    expectedStartTimeMs = testStartTimeMs,
                    expectedEndTimeMs = testStartTimeMs + 100,
                    expectedParentId = checkNotNull(expectedParentId),
                    expectedTraceId = traceRootSpan.traceId,
                    expectedUserSessionId = session.getUserSessionId()
                )

                assertEmbraceSpanData(
                    span = spansMap["completed-span"],
                    expectedStartTimeMs = testStartTimeMs + 100,
                    expectedEndTimeMs = testStartTimeMs + 300,
                    expectedParentId = expectedParentId,
                    expectedTraceId = traceRootSpan.traceId,
                    expectedErrorCode = ErrorCode.Failure,
                    expectedCustomAttributes = mapOf(Pair("test-attr", "false")),
                    expectedEvents = listOf(
                        SpanEvent(
                            name = "failure time",
                            timestampNanos = (testStartTimeMs + 300).millisToNanos(),
                            attributes = listOf(Attribute("retry", "1"))
                        )
                    ),
                    expectedUserSessionId = session.getUserSessionId()
                )

                assertEmbraceSpanData(
                    span = spansMap["bonus-span"],
                    expectedStartTimeMs = testStartTimeMs + 300,
                    expectedEndTimeMs = testStartTimeMs + 301,
                    expectedParentId = expectedParentId,
                    expectedTraceId = traceRootSpan.traceId,
                    expectedUserSessionId = session.getUserSessionId()
                )

                assertEmbraceSpanData(
                    span = spansMap["bonus-span-2"],
                    expectedStartTimeMs = testStartTimeMs + 310,
                    expectedEndTimeMs = testStartTimeMs + 600,
                    expectedParentId = expectedParentId,
                    expectedTraceId = traceRootSpan.traceId,
                    expectedUserSessionId = session.getUserSessionId()
                )

                assertEmbraceSpanData(
                    span = sessionPartSpan,
                    expectedStartTimeMs = sessionStartTimeMs,
                    expectedEndTimeMs = sessionEndTimeMs,
                    expectedParentId = OtelIds.INVALID_SPAN_ID,
                    expectedUserSessionId = session.getUserSessionId(),
                    private = false
                )

                val snapshots = checkNotNull(session.data.spanSnapshots).associateBy { it.name }
                val unendingSpanSnapshot = checkNotNull(snapshots["unending-span"])
                unendingSpanSnapshot.assertIsTypePerformance()
                assertEmbraceSpanData(
                    span = unendingSpanSnapshot,
                    expectedStartTimeMs = testStartTimeMs + 600,
                    expectedEndTimeMs = null,
                    expectedParentId = OtelIds.INVALID_SPAN_ID,
                    expectedStatus = Span.Status.Unset,
                    expectedCustomAttributes = mapOf(Pair("unending-key", "42")),
                    expectedEvents = listOf(
                        SpanEvent(
                            name = "unending-event",
                            timestampNanos = (testStartTimeMs + 700).millisToNanos(),
                            attributes = emptyList()
                        )
                    )
                )
            },
            otelExportAssertion = {
                val sessionPartSpan = awaitSpansWithType(2, EmbType.Ux.Session).last().toEmbracePayload()
                val userSessionId = checkNotNull(sessionPartSpan.attributes?.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
                val span = awaitSpans(1) { it.name == "test-trace-root" }.single().toEmbracePayload()
                assertEquals(userSessionId, span.attributes?.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
            }
        )
    }

    @Test
    fun `span can be parented by a span created on a different thread`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    val latch = CountDownLatch(1)
                    val parentThreadId = Thread.currentThread().compatThreadId()
                    var childThreadId: Long = -1L
                    val parent = checkNotNull(embrace.startSpan("parent"))
                    val currentContext = OtelJavaContext.current()
                    var currentContext2: OtelJavaContext? = null
                    executor.submit {
                        childThreadId = Thread.currentThread().compatThreadId()
                        currentContext2 = OtelJavaContext.current()
                        val child = checkNotNull(embrace.startSpan(name = "child", parent = parent))
                        assertTrue(child.end())
                        latch.countDown()
                    }
                    latch.await(1, TimeUnit.SECONDS)
                    assertTrue(parent.end())
                    assertNotEquals(-1L, childThreadId)
                    assertNotEquals(parentThreadId, childThreadId)
                    assertEquals(currentContext, currentContext2)
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val spans = checkNotNull(session.data.spans).associateBy { it.name }
                val parentSpan = checkNotNull(spans["parent"])
                val childSpan = checkNotNull(spans["child"])
                assertEquals(parentSpan.traceId, childSpan.traceId)
                assertEquals(parentSpan.spanId, childSpan.parentSpanId)
            }
        )
    }

    @Test
    fun `can only create span if there is a valid session`() {
        testRule.runTest(
            preSdkStartAction = {
                assertEquals(NoopEmbraceSdkSpan, embrace.startSpan("test"))
            },
            testCaseAction = {
                recordSession {
                    assertTrue(embrace.startSpan("test").isRecording)
                }
                assertEquals(NoopEmbraceSdkSpan, embrace.startSpan("test"))
                recordSession {
                    assertTrue(embrace.startSpan("test").isRecording)
                }
            }
        )
    }

    @Test
    fun `completed spans recorded before start are delivered in the first session`() {
        var startTimeMs = 0L
        testRule.runTest(
            preSdkStartAction = {
                startTimeMs = clock.now()
                assertTrue(
                    embrace.recordCompletedSpan(
                        name = "pre-start-span",
                        startTimeMs = startTimeMs,
                        endTimeMs = startTimeMs + 50L,
                    ) {
                        setAttribute("key", "value")
                    }
                )
            },
            testCaseAction = {
                recordSession()
            },
            assertAction = {
                val span = getSingleSessionEnvelope().findSpanByName(name = "pre-start-span")
                assertEquals(startTimeMs.millisToNanos(), span.startTimeNanos)
                assertEquals((startTimeMs + 50L).millisToNanos(), span.endTimeNanos)
                assertEquals("value", span.attributes?.findAttributeValue("key"))
            }
        )
    }

    @Test
    fun `exception recorded in a completed span action is exported as an exception event`() {
        var eventTimeMs = 0L
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    eventTimeMs = clock.now()
                    assertTrue(
                        embrace.recordCompletedSpan(
                            name = "completed-with-exception",
                            startTimeMs = eventTimeMs - 50L,
                            endTimeMs = eventTimeMs,
                        ) {
                            recordException(IllegalStateException("boom"), mapOf("key" to "value"))
                        }
                    )
                }
            },
            assertAction = {
                val span = getSingleSessionEnvelope().findSpanByName(name = "completed-with-exception")
                val event = checkNotNull(span.events).single()
                assertEquals("exception", event.name)
                assertEquals(eventTimeMs.millisToNanos(), event.timestampNanos)
                with(checkNotNull(event.attributes)) {
                    assertEquals("value", findAttributeValue("key"))
                    assertEquals("java.lang.IllegalStateException", findAttributeValue(ExceptionAttributes.EXCEPTION_TYPE))
                    assertEquals("boom", findAttributeValue(ExceptionAttributes.EXCEPTION_MESSAGE))
                }
            }
        )
    }

    @Test
    fun `span links`() {
        val fakeSpan = FakeEmbraceSdkSpan.started()
        val remoteSpanContext = fakeSpan.spanContext.toOtelSpanContext()
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    clock.tick(100L)
                    val op = checkNotNull(embrace.startSpan("my-op"))
                    clock.tick(100L)
                    val op2 = checkNotNull(embrace.startSpan("my-op-2"))
                    clock.tick(100L)
                    op2.addLink(op, mapOf("test" to "value"))
                    op2.addLink(remoteSpanContext.toEmbraceSpanContext())
                    op2.end()
                    op.end()
                }
            },
            assertAction = {
                with(getSingleSessionEnvelope()) {
                    val op = findSpanByName(name = "my-op")
                    val op2 = findSpanByName(name = "my-op-2")
                    assertTrue(checkNotNull(getSessionPartSpan()).hasLinkToEmbraceSpan(op2, LinkType.EndedIn))
                    assertTrue(op2.hasLinkToEmbraceSpan(checkNotNull(getSessionPartSpan()), LinkType.EndSessionPart))

                    val links = checkNotNull(op2.findCustomLinks())
                    links[0].validateLinkToSpan(linkedSpan = op, expectedAttributes = mapOf("test" to "value"))
                    links[1].validateLinkToSpanContext(remoteSpanContext)
                }
            },
            otelExportAssertion = {
                val sessionPartSpan = awaitSpansWithType(1, EmbType.Ux.Session).single().toEmbracePayload()
                val linkedToSpan = awaitSpans(1) { it.name == "my-op" }.single().toEmbracePayload()
                val spanWithLinks = awaitSpans(1) { it.name == "my-op-2" }.single().toEmbracePayload()
                assertTrue(sessionPartSpan.hasLinkToEmbraceSpan(spanWithLinks, LinkType.EndedIn))
                assertTrue(spanWithLinks.hasLinkToEmbraceSpan(sessionPartSpan, LinkType.EndSessionPart))

                val links = checkNotNull(spanWithLinks.findCustomLinks())
                links[0].validateLinkToSpan(linkedSpan = linkedToSpan, expectedAttributes = mapOf("test" to "value"))
                assertTrue(links[1].isLinkedToSpanContext(remoteSpanContext))
            }
        )
    }

    @Test
    fun `start span with start action`() {
        val fakeSpan = FakeEmbraceSdkSpan.started()
        val remoteSpanContext = fakeSpan.spanContext.toOtelSpanContext()
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    clock.tick(100L)
                    val op = checkNotNull(embrace.startSpan("my-op"))
                    clock.tick(100L)
                    val op2 = embrace.startSpan("my-op-2") {
                        setAttribute("key", "value")
                        addLink(op, mapOf("test" to "value"))
                        addLink(remoteSpanContext.toEmbraceSpanContext())
                    }
                    clock.tick(100L)
                    op2.end()
                    op.end()
                }
            },
            assertAction = {
                with(getSingleSessionEnvelope()) {
                    val op = findSpanByName(name = "my-op")
                    val op2 = findSpanByName(name = "my-op-2")
                    assertEquals("value", op2.attributes?.findAttributeValue("key"))
                    val links = checkNotNull(op2.findCustomLinks())
                    assertEquals(2, links.size)
                    links[0].validateLinkToSpan(linkedSpan = op, expectedAttributes = mapOf("test" to "value"))
                    links[1].validateLinkToSpanContext(remoteSpanContext)
                }
            },
            otelExportAssertion = {
                val linkedToSpan = awaitSpans(1) { it.name == "my-op" }.single().toEmbracePayload()
                val spanWithLinks = awaitSpans(1) { it.name == "my-op-2" }.single().toEmbracePayload()
                assertEquals("value", spanWithLinks.attributes?.findAttributeValue("key"))
                val links = checkNotNull(spanWithLinks.findCustomLinks())
                assertEquals(2, links.size)
                links[0].validateLinkToSpan(linkedSpan = linkedToSpan, expectedAttributes = mapOf("test" to "value"))
                assertTrue(links[1].isLinkedToSpanContext(remoteSpanContext))
            }
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun `correct session id populated in spans`() {
        testRule.runTest(
            testCaseAction = {
                val span1 = checkNotNull(embrace.createSpan("span1"))
                val span2 = checkNotNull(embrace.createSpan("span2"))
                recordSession {
                    span1.start()
                    span2.start()
                    span1.end()
                }

                recordSession {
                    span2.end()
                }
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2)
                sessions.forEach { it.assertSessionIds() }
                // Different session parts have unique part IDs
                assertNotEquals(sessions.first().getSessionPartId(), sessions.last().getSessionPartId())

                val span1 = sessions.first().findSpanByName("span1")
                val span2 = sessions.last().findSpanByName("span2")

                // Both spans were started during session1, so they carry session1's user session ID
                val session1Id = sessions.first().getUserSessionId()
                assertEquals(session1Id, span1.attributes?.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
                assertEquals(session1Id, span2.attributes?.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
            },
            otelExportAssertion = {
                // Get the session ID from a session part span exported via OTel
                val sessionPartSpan = awaitSpansWithType(2, EmbType.Ux.Session).first().toEmbracePayload()
                val expectedUserSessionId = checkNotNull(sessionPartSpan.attributes?.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
                val span1 = awaitSpans(1) { it.name == "span1" }.single().toEmbracePayload()
                val span2 = awaitSpans(1) { it.name == "span2" }.single().toEmbracePayload()
                assertEquals(expectedUserSessionId, span1.attributes?.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
                assertEquals(expectedUserSessionId, span2.attributes?.findAttributeValue(EmbSessionAttributes.EMB_USER_SESSION_ID))
            }
        )
    }

    private fun EmbracePayloadAssertionInterface.getSdkInitSpanFromBackgroundActivity(): List<Span> {
        val lastSentBackgroundActivity = getSingleSessionEnvelope(ProcessState.Background)
        val spans = checkNotNull(lastSentBackgroundActivity.data.spans)
        return spans.filter { it.name == "emb-sdk-init" }
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
