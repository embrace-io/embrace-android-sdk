package io.embrace.android.embracesdk.testcases

import io.embrace.android.embracesdk.session.UserSessionEvent
import io.embrace.android.embracesdk.session.UserSessionEventListener
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Red-team test: a removal made before Embrace.start() against a listener that start registers afterwards.
 *
 * Belongs at embrace-android-sdk/src/integrationTest/kotlin/io/embrace/android/embracesdk/testcases/.
 * Run with `./gradlew verify --continue`.
 *
 * UserSessionApi.removeUserSessionEventListener says "Has no effect if the listener is not registered", and
 * UserSessionConfig.addListener says the listener is invoked "until it is removed". A removal that returned before
 * start() was called is buffered and replayed after the start block's listeners are registered, so "remove, then
 * add" ends with the listener removed.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class RedTeamRemoveListenerBeforeStartTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Test
    fun `control - a listener registered at start with no earlier removal receives the active user session`() {
        val events = CopyOnWriteArrayList<UserSessionEvent>()
        val listener = UserSessionEventListener { events.add(it) }

        testRule.runTest(
            sdkConfig = { userSession { addListener(listener) } },
            testCaseAction = {
                recordSession {
                    awaitUserSessionEvents()
                }
            },
            assertAction = {
                assertEquals(1, events.count { it is UserSessionEvent.UserSessionActive })
            },
        )
    }

    @Test
    fun `a listener removed before start and then registered at start receives events`() {
        val events = CopyOnWriteArrayList<UserSessionEvent>()
        val listener = UserSessionEventListener { events.add(it) }

        testRule.runTest(
            preSdkStartAction = {
                // not registered yet, so this has nothing to remove
                embrace.removeUserSessionEventListener(listener)
            },
            sdkConfig = { userSession { addListener(listener) } },
            testCaseAction = {
                recordSession {
                    awaitUserSessionEvents()
                    embrace.endUserSession()
                    awaitUserSessionEvents()
                }
            },
            assertAction = {
                assertTrue("listener received no events: $events", events.isNotEmpty())
                assertTrue(events.first() is UserSessionEvent.UserSessionActive)
                assertEquals(1, events.count { it is UserSessionEvent.UserSessionEnded })
            },
        )
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
