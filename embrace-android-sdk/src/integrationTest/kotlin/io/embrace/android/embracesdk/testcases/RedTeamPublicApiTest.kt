package io.embrace.android.embracesdk.testcases

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.getLogOfType
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.network.http.HttpMethod
import io.embrace.android.embracesdk.otel.kotlin.toEmbraceSpanContext
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.opentelemetry.kotlin.context.rootContext
import io.opentelemetry.kotlin.propagation.createMapTextMapGetter
import io.opentelemetry.kotlin.propagation.createW3CTraceContextPropagator
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import io.opentelemetry.kotlin.tracing.createSpanContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * Red-team tests through the public API, on fakes, in both OTel modes.
 * Belongs at embrace-android-sdk/src/integrationTest/kotlin/io/embrace/android/embracesdk/testcases/.
 * Modeled on OtelApiInteropTest, NetworkRequestApiTest and LogFeatureTest.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class RedTeamPublicApiTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    // C7 2.3 and 2.5: the TracingApi KDoc tells apps to extract a remote parent from a traceparent header. A backend that
    // did not sample the trace sends flags 00.
    @Test
    fun `C7 2_5 span parented to an unsampled traceparent is recorded`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    val headers = mapOf("traceparent" to "00-$REMOTE_TRACE_ID-$REMOTE_SPAN_ID-00")
                    val context = createW3CTraceContextPropagator().extract(rootContext(), headers, createMapTextMapGetter())
                    val remote = context.span.spanContext.toEmbraceSpanContext()
                    assertTrue(remote.isValid)
                    assertTrue(remote.isRemote)
                    assertFalse(remote.traceFlags.isSampled)

                    val span = embrace.startSpan("remote-child", parent = remote)
                    assertTrue("startSpan returned a no-op span for an unsampled remote parent", span.isRecording)
                    span.end()
                    assertTrue(embrace.recordCompletedSpan("remote-completed", clock.now() - 10, clock.now(), parent = remote))
                }
            },
            assertAction = {
                val spans = checkNotNull(getSingleSessionEnvelope().data.spans)
                listOf("remote-child", "remote-completed").forEach { name ->
                    with(spans.single { it.name == name }) {
                        assertEquals(REMOTE_TRACE_ID, traceId)
                        assertEquals(REMOTE_SPAN_ID, parentSpanId)
                    }
                }
            },
        )
    }

    // C7 2.5: the other route the KDoc gives, createSpanContext(), leaves isSampled false unless the app sets it.
    @Test
    fun `C7 2_5 span parented to createSpanContext defaults is recorded`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    val remote = createSpanContext(REMOTE_TRACE_ID, REMOTE_SPAN_ID) { isRemote = true }.toEmbraceSpanContext()
                    val span = embrace.startSpan("remote-child", parent = remote)
                    assertTrue("startSpan returned a no-op span", span.isRecording)
                    span.end()
                }
            },
            assertAction = {
                val spans = checkNotNull(getSingleSessionEnvelope().data.spans)
                assertEquals(REMOTE_SPAN_ID, spans.single { it.name == "remote-child" }.parentSpanId)
            },
        )
    }

    // C8 3.L7: a span action that throws keeps the span and what the action added before the throw
    // (SdkApiDispatcher.guardSpanAction). The log DSL should not lose the log either.
    @Test
    fun `C8 3_L7 log whose action throws after setException is still recorded`() {
        testRule.runTest(
            testCaseAction = {
                embrace.logMessage("payment failed", Severity.Error) {
                    setException(IllegalStateException("boom"))
                    error("bug in app code")
                }
                clock.tick(2000L)
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLogOfType(EmbType.System.Exception)
                assertEquals("payment failed", log.body)
                assertEquals("boom", log.attributes?.findAttributeValue(ExceptionAttributes.EXCEPTION_MESSAGE))
            },
        )
    }

    // C8 3.N11: the same for the network request DSL: the outcome was set before the throw.
    @Test
    fun `C8 3_N11 network request whose action throws after completed is still recorded`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    clock.tick(5)
                    embrace.recordNetworkRequest(URL, HttpMethod.Get, clock.now() - 5, clock.now()) {
                        completed(200)
                        error("bug in app code")
                    }
                }
            },
            assertAction = {
                val spans = getSingleSessionEnvelope().data.spans.orEmpty()
                assertEquals(1, spans.count { it.attributes?.findAttributeValue("http.request.method") != null })
            },
        )
    }

    // C8 3.N4: CompletedNetworkRequestDsl KDoc: "[statusCode] must be in the range 100 to 599."
    @Test
    fun `C8 3_N4 status codes outside 100 to 599 are not exported as given`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    clock.tick(5)
                    listOf(0, -1, 99, 600, Int.MAX_VALUE).forEach { code ->
                        embrace.recordNetworkRequest(URL, HttpMethod.Get, clock.now() - 5, clock.now()) { completed(code) }
                    }
                }
            },
            assertAction = {
                val spans = getSingleSessionEnvelope().data.spans.orEmpty()
                val codes = spans.mapNotNull { it.attributes?.findAttributeValue("http.response.status_code") }
                assertEquals("out-of-range status codes were exported", emptyList<String>(), codes)
            },
        )
    }

    // C8 3.N6: NetworkRequestApi KDoc: endTimeMs "Must be greater than startTimeMs".
    @Test
    fun `C8 3_N6 request that ends before it starts is not recorded`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    clock.tick(5)
                    embrace.recordNetworkRequest(URL, HttpMethod.Get, clock.now(), clock.now() - 5) { completed(200) }
                }
            },
            assertAction = {
                val spans = getSingleSessionEnvelope().data.spans.orEmpty()
                assertEquals(0, spans.count { it.attributes?.findAttributeValue("http.request.method") != null })
            },
        )
    }

    // C8 3.N5: NetworkRequestApi KDoc: url "Must start with http:// or https://".
    @Test
    fun `C8 3_N5 empty url is not recorded`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    clock.tick(5)
                    embrace.recordNetworkRequest("", HttpMethod.Get, clock.now() - 5, clock.now()) { completed(200) }
                }
            },
            assertAction = {
                val spans = getSingleSessionEnvelope().data.spans.orEmpty()
                assertEquals(0, spans.count { it.attributes?.findAttributeValue("http.request.method") != null })
            },
        )
    }

    @Test
    fun `C8 3_N5 url without a scheme is not recorded`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    clock.tick(5)
                    embrace.recordNetworkRequest("embrace.io/path", HttpMethod.Get, clock.now() - 5, clock.now()) { completed(200) }
                }
            },
            assertAction = {
                val spans = getSingleSessionEnvelope().data.spans.orEmpty()
                assertEquals(
                    "a url that does not start with http:// or https:// was recorded",
                    0,
                    spans.count { it.attributes?.findAttributeValue("http.request.method") != null },
                )
            },
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()

        const val REMOTE_TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736"
        const val REMOTE_SPAN_ID = "00f067aa0ba902b7"
        const val URL = "https://embrace.io/path"
    }
}
