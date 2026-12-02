package io.embrace.android.embracesdk.testcases

import io.embrace.android.embracesdk.LastRunEndState
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * Validation of the basic and miscellaneous functionality of the Android SDK
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class PublicApiTest(
    private val otelSdkMode: OtelSdkMode,
) {

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()

        val validPattern = Regex("^00-" + "[0-9a-fA-F]{32}" + "-" + "[0-9a-fA-F]{16}" + "-01$")
    }

    private val instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(networkSpanForwarding = true))

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Test
    fun `getCurrentUserSessionId returns the user session id when SDK is started and foreground session is active`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                recordSession {
                    assertNotNull(embrace.currentUserSessionId)
                }
            }
        )
    }

    @Test
    fun `getCurrentUserSessionId returns the user session id when SDK is started and background session is active`() {
        var foregroundUserSessionId: String? = null
        var backgroundUserSessionId: String? = null
        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(100f)),
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                recordSession {
                    foregroundUserSessionId = embrace.currentUserSessionId
                }
                backgroundUserSessionId = embrace.currentUserSessionId
            },
            assertAction = {
                assertNotNull(backgroundUserSessionId)
                assertEquals(foregroundUserSessionId, backgroundUserSessionId)
            }
        )
    }

    @Test
    fun `currentUserSessionId is stable across FG to BG to FG transition`() {
        val ids = mutableListOf<String?>()
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                recordSession {
                    ids.add(embrace.currentUserSessionId)
                }
                ids.add(embrace.currentUserSessionId)
                recordSession {
                    ids.add(embrace.currentUserSessionId)
                }
            },
            assertAction = {
                assertEquals(3, ids.size)
                assertTrue(ids.all { it != null })
                assertEquals(ids[0], ids[1])
                assertEquals(ids[1], ids[2])
            }
        )
    }

    @Test
    fun `getLastRunEndState() behaves as expected and its calls are counted`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            preSdkStartAction = {
                assertEquals(LastRunEndState.INVALID, embrace.lastRunEndState)
            },
            testCaseAction = {
                recordSession {
                    assertEquals(LastRunEndState.CLEAN_EXIT, embrace.lastRunEndState)
                }
            },
            assertAction = {
                val attrs = checkNotNull(getSingleSessionEnvelope().findSessionPartSpan().attributes)
                assertEquals("2", attrs.findAttributeValue("emb.usage.get_last_run_end_state"))
            }
        )
    }

    @Test
    fun `test sdk time`() {
        testRule.runTest(
            testCaseAction = {
                assertEquals(clock.now(), embrace.getSdkCurrentTimeMs())
                clock.tick()
                assertEquals(clock.now(), embrace.getSdkCurrentTimeMs())
            }
        )
    }
}
