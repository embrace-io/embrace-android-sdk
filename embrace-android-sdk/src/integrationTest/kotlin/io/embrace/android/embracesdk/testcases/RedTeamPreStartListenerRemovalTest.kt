package io.embrace.android.embracesdk.testcases

import io.embrace.android.embracesdk.session.UserSessionEvent
import io.embrace.android.embracesdk.session.UserSessionEventListener
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class RedTeamPreStartListenerRemovalTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Test
    fun `removeUserSessionEventListener before start does not remove a listener registered during start`() {
        val events = CopyOnWriteArrayList<UserSessionEvent>()
        val listener = UserSessionEventListener { events.add(it) }

        testRule.runTest(
            preSdkStartAction = {
                embrace.removeUserSessionEventListener(listener)
            },
            sdkConfig = {
                userSession {
                    addListener(listener)
                }
            },
            testCaseAction = {
                recordSession {
                    awaitUserSessionEvents()
                }
            },
            assertAction = {
                assertTrue(events.any { it is UserSessionEvent.UserSessionActive })
            },
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
