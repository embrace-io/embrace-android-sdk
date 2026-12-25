package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.assertions.findEventsOfType
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.config.behavior.OtelBehavior
import io.embrace.android.embracesdk.internal.config.remote.DataRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.UiRemoteConfig
import io.embrace.android.embracesdk.internal.config.resolved.BreadcrumbConfig
import io.embrace.android.embracesdk.internal.instrumentation.fcm.PushNotificationBreadcrumb.NotificationType
import io.embrace.android.embracesdk.internal.instrumentation.fcm.fcmDataSource
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.otel.sdk.hasEmbraceAttribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.network.http.HttpMethod
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class DataCaptureLimitTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Test
    fun `data capture limit reset between sessions`() {
        testRule.runTest(
            testCaseAction = {
                val msg = "Hello, world!"
                recordSession {
                    repeat(200) {
                        embrace.addBreadcrumb(msg)
                    }
                }
                recordSession {
                    repeat(300) {
                        embrace.addBreadcrumb(msg)
                    }
                }
            },
            assertAction = {
                val envelopes = getSessionEnvelopes(2)
                assertBreadcrumbsMatchLimit(envelopes[0])
                assertBreadcrumbsMatchLimit(envelopes[1])
            }
        )
    }

    /**
     * The session span caps breadcrumbs at [BreadcrumbConfig.customLimit] as well as the breadcrumb data
     * source. Raising the remote limit above [BreadcrumbConfig.DEFAULT_LIMIT] proves that the session span reads the
     * configured value rather than falling back to the default.
     */
    @Test
    fun `remotely raised breadcrumb limit is honoured by the session span`() {
        val raisedLimit = BreadcrumbConfig.DEFAULT_LIMIT + 50
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(uiConfig = UiRemoteConfig(breadcrumbs = raisedLimit)),
            testCaseAction = {
                recordSession {
                    repeat(raisedLimit + 10) {
                        embrace.addBreadcrumb("Hello, world!")
                    }
                }
            },
            assertAction = {
                val sessionPartSpan = getSessionEnvelopes(1).single().findSessionPartSpan()
                assertEquals(raisedLimit, sessionPartSpan.findEventsOfType(EmbType.System.Breadcrumb).size)
            }
        )
    }

    @Test
    fun `low span event limit is honoured by the session span`() {
        val limit = 20
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                dataConfig = DataRemoteConfig(maxSpanEventsPerSessionPart = limit)
            ),
            testCaseAction = {
                recordSession {
                    repeat(limit + 30) {
                        logPushNotification()
                    }
                    // breadcrumbs draw from their own budget, so they are still added once span events are exhausted
                    repeat(10) {
                        embrace.addBreadcrumb("crumb-$it")
                    }
                }
                recordSession {
                    repeat(limit + 5) {
                        logPushNotification()
                    }
                }
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2).map { it.findSessionPartSpan() }
                assertEquals(limit, first.countEvents(EmbType.System.PushNotification))
                assertEquals(10, first.countEvents(EmbType.System.Breadcrumb))
                assertEquals("30", first.attributes?.findAttributeValue(SPAN_EVENT_DROP))
                assertEquals(limit, second.countEvents(EmbType.System.PushNotification))
                assertEquals("5", second.attributes?.findAttributeValue(SPAN_EVENT_DROP))
            }
        )
    }

    @Test
    fun `remote span limits cap custom and network spans separately and reset each part`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                dataConfig = DataRemoteConfig(maxCustomSpansPerSession = 3, maxNetworkSpansPerSession = 2)
            ),
            testCaseAction = {
                recordSession {
                    repeat(5) {
                        embrace.startSpan("first-$it").end()
                    }
                    repeat(4) {
                        recordNetworkRequest()
                    }
                }
                recordSession {
                    repeat(4) {
                        recordNetworkRequest()
                    }
                    repeat(5) {
                        embrace.startSpan("second-$it").end()
                    }
                }
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2)
                assertEquals(3, first.customSpanNames("first-").size)
                assertEquals(2, first.findSpansOfType(EmbType.Performance.Network).size)
                val firstAttrs = first.findSessionPartSpan().attributes
                assertEquals("2", firstAttrs?.findAttributeValue(SPAN_DROP))
                assertEquals("2", firstAttrs?.findAttributeValue(NETWORK_SPAN_DROP))
                assertEquals(3, second.customSpanNames("second-").size)
                assertEquals(2, second.findSpansOfType(EmbType.Performance.Network).size)
                val secondAttrs = second.findSessionPartSpan().attributes
                assertEquals("2", secondAttrs?.findAttributeValue(SPAN_DROP))
                assertEquals("2", secondAttrs?.findAttributeValue(NETWORK_SPAN_DROP))
            }
        )
    }

    @Test
    fun `remote custom span limit of zero drops every custom span and leaves network spans`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                dataConfig = DataRemoteConfig(maxCustomSpansPerSession = 0)
            ),
            testCaseAction = {
                recordSession {
                    assertFalse(embrace.startSpan("started").isRecording)
                    assertFalse(embrace.recordCompletedSpan("completed", clock.now() - 10, clock.now(), action = null))
                    recordNetworkRequest()
                }
            },
            assertAction = {
                val session = getSessionEnvelopes(1).single()
                assertEquals(emptyList<String>(), session.customSpanNames("started") + session.customSpanNames("completed"))
                assertEquals(1, session.findSpansOfType(EmbType.Performance.Network).size)
                assertEquals("2", session.findSessionPartSpan().attributes?.findAttributeValue(SPAN_DROP))
            }
        )
    }

    private fun logPushNotification() {
        checkNotNull(fcmDataSource).logPushNotification(
            "title",
            "body",
            "from",
            "id",
            1,
            NotificationType.NotificationAndData,
        )
    }

    private fun EmbraceActionInterface.recordNetworkRequest() {
        embrace.recordNetworkRequest(NETWORK_URL, HttpMethod.Get, clock.now() - 10, clock.now()) {
            completed(200)
        }
    }

    private fun Span.countEvents(type: EmbType): Int = events.orEmpty().count { it.hasEmbraceAttribute(type) }

    private fun Envelope<SessionPartPayload>.customSpanNames(prefix: String): List<String> =
        data.spans.orEmpty().mapNotNull { it.name }.filter { it.startsWith(prefix) }

    private fun assertBreadcrumbsMatchLimit(envelope: Envelope<SessionPartPayload>) {
        val sessionPartSpan = envelope.findSessionPartSpan()
        val crumbs = sessionPartSpan.findEventsOfType(EmbType.System.Breadcrumb)
        assertEquals(BreadcrumbConfig.DEFAULT_LIMIT, crumbs.size)
    }

    internal companion object {
        private const val NETWORK_URL = "https://embrace.io/limited"
        private const val SPAN_DROP = "emb.private.applied_limit.span.drop"
        private const val NETWORK_SPAN_DROP = "emb.private.applied_limit.network_span.drop"
        private const val SPAN_EVENT_DROP = "emb.private.applied_limit.span_event.drop"

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
