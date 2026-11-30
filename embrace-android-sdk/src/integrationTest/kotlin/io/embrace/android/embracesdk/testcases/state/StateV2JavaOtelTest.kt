package io.embrace.android.embracesdk.testcases.state

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The newer state model does not run on the Java OpenTelemetry implementation, whatever its switch says.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateV2JavaOtelTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.COMPAT, ::stateV2Setup)

    @Test
    fun `the Java OpenTelemetry mode keeps using the older state model`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    reportTestState("a")
                    embrace.logMessage("after a", Severity.INFO)
                    val span = embrace.startSpan("across b")
                    reportTestState("b")
                    span?.stop()
                }
            },
            assertAction = {
                assertFalse(testRule.services.configService.stateV2Enabled)
                val part = getSingleSessionEnvelope()
                val stateSpans = part.findSpansOfType(EmbType.State)
                assertTrue(stateSpans.none { it.name == "emb-states" })
                val testState = stateSpans.single { it.name == "emb-state-test" }
                assertEquals(listOf("a", "b"), testState.events.orEmpty().map { it.attr("emb.state.new_value") })
                val logs = getSingleLogEnvelope().getLogs { true }
                assertEquals("a", logs.single { it.body == "after a" }.attr("emb.state.test"))

                val spans = part.data.spans.orEmpty() + part.data.spanSnapshots.orEmpty()
                spans.forEach { span ->
                    assertTrue(span.name, span.attributes.orEmpty().none { it.key?.startsWith("emb.app.state.") == true })
                }
                logs.forEach { log ->
                    assertTrue(log.body, log.attributes.orEmpty().none { it.key?.startsWith("emb.app.state.") == true })
                }
            },
        )
    }

    @Test
    fun `in the Java OpenTelemetry mode too, only a record whose caller set its timestamp gets the handling time attached`() {
        var handledAt = 0L
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val logger = testRule.services.otelSdkWrapper.sdkLogger
                    logger.emit(body = "no timestamp set")
                    embrace.logMessage("through the SDK's log API", Severity.INFO)
                    clock.tick(3_000)
                    handledAt = clock.now()
                    logger.emit(body = "timestamp set", timestamp = (handledAt - 2_000) * 1_000_000)
                }
            },
            assertAction = {
                val logs = getSingleLogEnvelope().getLogs { true }
                assertNull(logs.single { it.body == "no timestamp set" }.attr(HANDLED_AT))
                assertNull(logs.single { it.body == "through the SDK's log API" }.attr(HANDLED_AT))
                assertEquals((handledAt * 1_000_000).toString(), logs.single { it.body == "timestamp set" }.attr(HANDLED_AT))
            },
        )
    }

    private companion object {
        const val HANDLED_AT = "emb.observed_time_unix_nano"
    }
}
