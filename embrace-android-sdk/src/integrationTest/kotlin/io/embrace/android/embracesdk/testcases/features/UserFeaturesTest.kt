package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class UserFeaturesTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Test
    fun `user identifier setting and clearing`() {
        testRule.runTest(
            setupAction = {
                seedPersistedSdkState {
                    userId = "customId"
                }
            },
            testCaseAction = {
                recordSession {
                    assertEquals("customId", embrace.userIdentifier)
                }
                recordSession {
                    embrace.userIdentifier = null
                    assertNull(embrace.userIdentifier)
                }
                recordSession {
                    embrace.userIdentifier = "newId"
                    assertEquals("newId", embrace.userIdentifier)
                }
                recordSession()
            },
            assertAction = {
                val sessions = getSessionEnvelopes(4)
                sessions[0].assertUserId("customId")
                sessions[1].assertUserId(null)
                sessions[2].assertUserId("newId")
                sessions[3].assertUserId("newId")
            }
        )
    }

    @Test
    fun `last user identifier set before start replaces the persisted one on the first session`() {
        testRule.runTest(
            setupAction = {
                seedPersistedSdkState {
                    userId = "persistedId"
                }
            },
            preSdkStartAction = {
                embrace.userIdentifier = "ignored"
                embrace.userIdentifier = "u1"
            },
            testCaseAction = {
                recordSession {
                    assertEquals("u1", embrace.userIdentifier)
                }
            },
            assertAction = {
                getSingleSessionEnvelope().assertUserId("u1")
            }
        )
    }

    @Test
    fun `user identifier stays out of prefs`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    embrace.userIdentifier = "newId"
                }
                recordSession()
            },
            assertAction = {
                val sessions = getSessionEnvelopes(2)
                sessions[0].assertUserId("newId")
                sessions[1].assertUserId("newId")
                assertFalse(testRule.setup.defaultPrefs().contains("io.embrace.userid"))
            }
        )
    }

    private fun Envelope<SessionPartPayload>.assertUserId(userId: String?) {
        assertEquals(userId, checkNotNull(metadata).userId)
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
