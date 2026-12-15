package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.UiRemoteConfig
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbViewAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.actions.SessionPartTimestamps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class ViewFeatureTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode) {
        val workers = listOf(Worker.Background.PersistenceWorker, Worker.Background.PeriodicCacheWorker)
        EmbraceSetupInterface(workersToFake = workers).apply {
            workers.forEach { getFakedWorkerExecutor(it).blockingMode = false }
        }
    }

    @Test
    fun `view feature`() {
        var startTimeMs: Long = 0

        testRule.runTest(
            testCaseAction = {
                recordSession {
                    startTimeMs = clock.now()
                    embrace.startView("MyView")
                    clock.tick(1000L)
                    embrace.startView("AnotherView")
                    clock.tick(2000L)
                    embrace.endView("MyView")
                    embrace.endView("AnotherView")
                }
            },
            assertAction = {
                val viewSpans = getSingleSessionEnvelope().findSpansOfType(EmbType.Ux.View)
                assertEquals(3, viewSpans.size)

                with(viewSpans.single { it.attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME) == "MyView" }) {
                    assertEquals(startTimeMs, startTimeNanos?.nanosToMillis())
                    assertEquals(startTimeMs + 3000L, endTimeNanos?.nanosToMillis())
                    assertEquals("true", attributes?.findAttributeValue(EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION))
                }

                with(viewSpans.single { it.attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME) == "AnotherView" }) {
                    assertEquals(startTimeMs + 1000L, startTimeNanos?.nanosToMillis())
                    assertEquals(startTimeMs + 3000L, endTimeNanos?.nanosToMillis())
                    assertEquals("true", attributes?.findAttributeValue(EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION))
                }

                val autoInstrumentedViewSpan =
                    viewSpans.single { it.attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME) == ACTIVITY_VIEW_NAME }
                assertNotNull(autoInstrumentedViewSpan)
                assertNull(autoInstrumentedViewSpan.attributes?.findAttributeValue(EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION))
            },
            otelExportAssertion = {
                val manualViews = awaitSpansWithType(3, EmbType.Ux.View)
                    .map { span -> span.attributes.asMap().mapKeys { it.key.key } }
                    .filter { it[EmbViewAttributes.VIEW_NAME] != ACTIVITY_VIEW_NAME }
                assertEquals(2, manualViews.size)
                manualViews.forEach { assertEquals(true, it[EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION]) }
            },
        )
    }

    @Test
    fun `manual views are captured when activity capture is off`() {
        var startTimeMs: Long = 0

        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                enabledFeatures = FakeEnabledFeatureConfig(
                    activityBreadcrumbCapture = false,
                ),
            ),
            testCaseAction = {
                recordSession {
                    startTimeMs = clock.now()
                    assertTrue(embrace.startView("MyView"))
                    clock.tick(1500L)
                    assertTrue(embrace.endView("MyView"))
                }
            },
            assertAction = {
                with(getSingleSessionEnvelope().findSpansOfType(EmbType.Ux.View).single()) {
                    assertEquals("MyView", attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME))
                    assertEquals(startTimeMs, startTimeNanos?.nanosToMillis())
                    assertEquals(startTimeMs + 1500L, endTimeNanos?.nanosToMillis())
                    assertEquals("true", attributes?.findAttributeValue(EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION))
                }
            },
            otelExportAssertion = {
                val exportedAttributes = awaitSpansWithType(1, EmbType.Ux.View).single().attributes.asMap().mapKeys { it.key.key }
                assertEquals("MyView", exportedAttributes[EmbViewAttributes.VIEW_NAME])
                assertEquals(true, exportedAttributes[EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION])
            },
        )
    }

    @Test
    fun `a manual view stays open across activity stops and session part changes until endView`() {
        var startTimeMs: Long = 0
        var endTimeMs: Long = 0

        testRule.runTest(
            testCaseAction = {
                recordSession {
                    startTimeMs = clock.now()
                    assertTrue(embrace.startView("ChatBubble"))
                    clock.tick(1000L)
                    embrace.endUserSession()
                    clock.tick(1000L)
                }
                clock.tick(5000L)
                recordSession {
                    clock.tick(2000L)
                    endTimeMs = clock.now()
                    assertTrue(embrace.endView("ChatBubble"))
                }
            },
            assertAction = {
                val sessions = getSessionEnvelopes(3)
                sessions.take(2).forEach { session ->
                    assertNull(session.findViewSpan("ChatBubble"))
                    val snapshot = checkNotNull(
                        session.data.spanSnapshots?.single {
                            it.attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME) == "ChatBubble"
                        },
                    )
                    assertEquals(startTimeMs, snapshot.startTimeNanos?.nanosToMillis())
                    assertNull(snapshot.endTimeNanos)
                }
                assertNotNull(sessions[1].findViewSpan(ACTIVITY_VIEW_NAME))
                with(checkNotNull(sessions[2].findViewSpan("ChatBubble"))) {
                    assertEquals(startTimeMs, startTimeNanos?.nanosToMillis())
                    assertEquals(endTimeMs, endTimeNanos?.nanosToMillis())
                    assertEquals("true", attributes?.findAttributeValue(EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION))
                }
            },
        )
    }

    @Test
    fun `a manual view and an activity view with the same name are ended independently`() {
        var session: SessionPartTimestamps? = null
        var manualStartTimeMs: Long = 0
        var manualEndTimeMs: Long = 0

        testRule.runTest(
            testCaseAction = {
                session = recordSession {
                    assertTrue(embrace.endView(ACTIVITY_VIEW_NAME))
                    clock.tick(500L)
                    manualStartTimeMs = clock.now()
                    assertTrue(embrace.startView(ACTIVITY_VIEW_NAME))
                    clock.tick(1000L)
                    manualEndTimeMs = clock.now()
                    assertTrue(embrace.endView(ACTIVITY_VIEW_NAME))
                    clock.tick(1000L)
                }
            },
            assertAction = {
                val timestamps = checkNotNull(session)
                val viewSpans = getSingleSessionEnvelope().findSpansOfType(EmbType.Ux.View)
                assertEquals(2, viewSpans.size)
                val (manualSpans, activitySpans) = viewSpans.partition {
                    it.attributes?.findAttributeValue(EmbCommonAttributes.EMB_MANUAL_INSTRUMENTATION) == "true"
                }
                with(activitySpans.single()) {
                    assertEquals(ACTIVITY_VIEW_NAME, attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME))
                    assertEquals(timestamps.foregroundTimeMs, startTimeNanos?.nanosToMillis())
                    assertEquals(timestamps.endTimeMs, endTimeNanos?.nanosToMillis())
                }
                with(manualSpans.single()) {
                    assertEquals(ACTIVITY_VIEW_NAME, attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME))
                    assertEquals(manualStartTimeMs, startTimeNanos?.nanosToMillis())
                    assertEquals(manualEndTimeMs, endTimeNanos?.nanosToMillis())
                }
            },
        )
    }

    @Test
    fun `manual and activity views share fragmentLimit per session part`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                uiConfig = UiRemoteConfig(fragments = 3),
            ),
            testCaseAction = {
                recordSession {
                    assertTrue(embrace.startView("Manual1"))
                    assertTrue(embrace.startView("Manual2"))
                    assertFalse(embrace.startView("Manual3"))
                    embrace.endView("Manual1")
                    embrace.endView("Manual2")
                }
                assertFalse(embrace.startView("BackgroundView"))
                recordSession {
                    assertTrue(embrace.startView("Manual3"))
                    embrace.endView("Manual3")
                }
            },
            assertAction = {
                val (firstSession, secondSession) = getSessionEnvelopes(2)
                assertEquals(setOf(ACTIVITY_VIEW_NAME, "Manual1", "Manual2"), firstSession.viewNames())
                assertEquals(setOf(ACTIVITY_VIEW_NAME, "Manual3"), secondSession.viewNames())
            },
        )
    }

    private fun Envelope<SessionPartPayload>.findViewSpan(name: String): Span? =
        findSpansOfType(EmbType.Ux.View).singleOrNull { it.attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME) == name }

    private fun Envelope<SessionPartPayload>.viewNames(): Set<String> =
        findSpansOfType(EmbType.Ux.View).mapNotNull { it.attributes?.findAttributeValue(EmbViewAttributes.VIEW_NAME) }.toSet()

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()

        private const val ACTIVITY_VIEW_NAME = "android.app.Activity"
    }
}
