package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeRedactionConfig
import io.embrace.android.embracesdk.internal.config.behavior.REDACTED_LABEL
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.assertions.assertMatches
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class SensitiveKeysRedactionFeatureTest(
    private val otelSdkMode: OtelSdkMode,
) {

    private val instrumentedConfig = FakeInstrumentedConfig(
        redaction = FakeRedactionConfig(sensitiveKeys = listOf("password"))
    )

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Test
    fun `custom span properties are redacted if they are sensitive`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                recordSession {
                    embrace.startSpan("test span")?.apply {
                        setAttribute("password", "1234")
                        setAttribute("not a password", "1234")
                        end()
                    }
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val recordedSpan = session.findSpanByName("test span")
                recordedSpan.attributes?.assertMatches(mapOf(
                    "password" to REDACTED_LABEL,
                    "not a password" to "1234"
                ))
            }
        )
    }

    @Test
    fun `log attribute keys over 128 characters are cut before they are matched against sensitive keys`() {
        val longSensitiveKey = "p".repeat(200)
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(
                redaction = FakeRedactionConfig(sensitiveKeys = listOf("p".repeat(128), longSensitiveKey)),
            ),
            testCaseAction = {
                recordSession {
                    embrace.logMessage("log", Severity.Info, mapOf("p".repeat(128) to "secret", longSensitiveKey to "secret"))
                }
            },
            assertAction = {
                val attributes = checkNotNull(getSingleLogEnvelope().data.logs?.single()?.attributes)
                    .associate { it.key to it.data }
                assertEquals(REDACTED_LABEL, attributes["p".repeat(128)])
                assertEquals("secret", attributes["p".repeat(125) + "..."])
            }
        )
    }

    @Test
    fun `custom span events are redacted if they are sensitive`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                recordSession {
                    embrace.startSpan("test span")?.apply {
                        addEvent("event", null, mapOf("password" to "123456", "status" to "ok"))
                        addEvent("anotherEvent", null, mapOf("password" to "654321", "someKey" to "someValue"))
                        end()
                    }
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val recordedSpan = session.findSpanByName("test span")

                val event = recordedSpan.events?.first { it.name == "event" }
                val anotherEvent = recordedSpan.events?.first { it.name == "anotherEvent" }
                event?.attributes?.assertMatches(mapOf(
                    "password" to REDACTED_LABEL,
                    "status" to "ok"
                ))
                anotherEvent?.attributes?.assertMatches(mapOf(
                    "password" to REDACTED_LABEL,
                    "someKey" to "someValue"
                ))
            }
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
