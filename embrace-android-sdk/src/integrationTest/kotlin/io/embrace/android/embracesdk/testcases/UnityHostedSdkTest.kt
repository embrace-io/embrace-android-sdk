package io.embrace.android.embracesdk.testcases

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.store.HostedBuildId
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * Validation of the internal API
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class UnityHostedSdkTest(
    private val otelSdkMode: OtelSdkMode,
) {

    private val instrumentedConfig = FakeInstrumentedConfig(
        project = FakeProjectConfig(
            appId = "abcde",
            appFramework = "unity"
        )
    )

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Test
    fun `unity without values should return defaults`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                recordSession()
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val res = checkNotNull(session.resource)
                assertEquals(AppFramework.Unity, res.appFramework)
                assertNull(res.hostedSdkVersion)
                assertNull(res.hostedPlatformVersion)
            }
        )
    }

    @Test
    fun `unity log messages are cut at 16384 characters`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                recordSession {
                    embrace.logMessage("m".repeat(16384), Severity.Info)
                    embrace.logMessage("n".repeat(16385), Severity.Info)
                }
            },
            assertAction = {
                val bodies = getSingleLogEnvelope().data.logs.orEmpty().mapNotNull { it.body }.toSet()
                assertEquals(setOf("m".repeat(16384), "n".repeat(16381) + "..."), bodies)
            }
        )
    }

    @Test
    fun `unity methods work in current session`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                recordSession {
                    EmbraceInternalApi.internalInterface.setHostedPlatformVersion("28.9.1")
                    EmbraceInternalApi.internalInterface.setHostedSdkVersion("1.2.3")
                    EmbraceInternalApi.internalInterface.addEnvelopeResource("unity_build_id", "unity build id")
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val res = checkNotNull(session.resource)
                assertEquals(AppFramework.Unity, res.appFramework)
                assertEquals("28.9.1", res.hostedPlatformVersion)
                assertEquals("1.2.3", res.hostedSdkVersion)
                assertEquals("unity build id", res.extras["unity_build_id"])
            }
        )
    }

    @Test
    fun `unity metadata already present from previous session`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                recordSession {
                    EmbraceInternalApi.internalInterface.setHostedPlatformVersion("28.9.1")
                    EmbraceInternalApi.internalInterface.setHostedSdkVersion("1.2.3")
                    EmbraceInternalApi.internalInterface.addEnvelopeResource("unity_build_id", "unity build id")
                }
                recordSession()
            },
            assertAction = {
                val session = getSessionEnvelopes(2).last()
                val res = checkNotNull(session.resource)
                assertEquals(AppFramework.Unity, res.appFramework)
                assertEquals("28.9.1", res.hostedPlatformVersion)
                assertEquals("1.2.3", res.hostedSdkVersion)
                assertEquals("unity build id", res.extras["unity_build_id"])
            }
        )
    }

    @Test
    fun `unity build id from the previous launch is on the first session part`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            setupAction = {
                seedPersistedSdkState { hostedBuildId = HostedBuildId("unity_build_id", "previous launch id") }
            },
            testCaseAction = {
                recordSession()
            },
            assertAction = {
                val res = checkNotNull(getSingleSessionEnvelope().resource)
                assertEquals("previous launch id", res.extras["unity_build_id"])
            }
        )
    }

    @Test
    fun `unity values from current session override previous values`() {
        testRule.runTest(
            instrumentedConfig = instrumentedConfig,
            testCaseAction = {
                recordSession {
                    EmbraceInternalApi.internalInterface.setHostedPlatformVersion("28.9.1")
                    EmbraceInternalApi.internalInterface.setHostedSdkVersion("1.2.3")
                    EmbraceInternalApi.internalInterface.addEnvelopeResource("unity_build_id", "unity build id")
                }

                recordSession {
                    EmbraceInternalApi.internalInterface.setHostedPlatformVersion("28.9.2")
                    EmbraceInternalApi.internalInterface.setHostedSdkVersion("1.2.4")
                    EmbraceInternalApi.internalInterface.addEnvelopeResource("unity_build_id", "new unity build id")
                }
            },
            assertAction = {
                val session = getSessionEnvelopes(2).last()
                val res = checkNotNull(session.resource)
                assertEquals(AppFramework.Unity, res.appFramework)
                assertEquals("28.9.2", res.hostedPlatformVersion)
                assertEquals("1.2.4", res.hostedSdkVersion)
                assertEquals("new unity build id", res.extras["unity_build_id"])
            }
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
