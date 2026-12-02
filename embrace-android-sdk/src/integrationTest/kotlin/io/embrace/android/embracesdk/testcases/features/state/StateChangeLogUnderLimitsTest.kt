package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.internal.config.remote.DataRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The change log is assembled from the journal when a part is delivered, so limits that trim the part's other telemetry do not affect it.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateChangeLogUnderLimitsTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = stateCaptureTestRule()

    @Suppress("DEPRECATION")
    @Test
    fun `a part whose spans and span events hit their limits still ends with its whole change log`() {
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                pctStateV2Enabled = 100.0f,
                pctMultiFilePersistenceEnabled = 100.0f,
                dataConfig = DataRemoteConfig(maxCustomSpansPerSession = SPAN_LIMIT, maxSpanEventsPerSessionPart = EVENT_LIMIT),
            ),
            testCaseAction = {
                recordSession {
                    val checkout = eventBus.declareState(CHECKOUT_STATE)
                    repeat(CHANGES) { eventBus.updateState(checkout, "step-$it", clock.tick(1)) }
                    repeat(SPAN_LIMIT + OVER_LIMIT) { embrace.startSpan("$SPAN_PREFIX$it")?.stop() }
                    repeat(EVENT_LIMIT + OVER_LIMIT) {
                        embrace.logPushNotification("title", "body", "from", "id", 1, 2, true, true)
                    }
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val spans = session.data.spans.orEmpty()
                assertEquals(SPAN_LIMIT, spans.count { it.name?.startsWith(SPAN_PREFIX) == true })
                assertEquals(EVENT_LIMIT, session.findSessionPartSpan().events?.size)

                assertEquals(1, spans.count { it.name == StateAttributeKeys.CHANGE_LOG_SPAN_NAME })
                val changes = session.stateChangeLog().stateChanges(CHECKOUT_STATE)
                assertEquals((0 until CHANGES).map { "step-$it" }, changes.map { it.newValue() })
            },
        )
    }

    private companion object {
        const val CHECKOUT_STATE = "checkout"
        const val SPAN_PREFIX = "work-"
        const val SPAN_LIMIT = 5
        const val EVENT_LIMIT = 10
        const val OVER_LIMIT = 5
        const val CHANGES = 30
    }
}
