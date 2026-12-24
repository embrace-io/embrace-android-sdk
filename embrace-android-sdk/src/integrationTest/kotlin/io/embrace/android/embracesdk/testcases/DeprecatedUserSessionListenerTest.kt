@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.testcases

import io.embrace.android.embracesdk.SessionStateEvent
import io.embrace.android.embracesdk.UserSessionListener
import io.embrace.android.embracesdk.session.UserSessionEvent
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
 * Verifies that 9.x [UserSessionListener] and [SessionStateEvent] code still compiles and works.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class DeprecatedUserSessionListenerTest(
    private val otelSdkMode: OtelSdkMode,
) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode = otelSdkMode)

    @Test
    fun `new and 9x listener shapes receive the same events`() {
        val newTypes = CopyOnWriteArrayList<String>()
        val oldObject = CopyOnWriteArrayList<String>()
        val oldLambda = CopyOnWriteArrayList<String>()
        lateinit var userSessionId: String

        testRule.runTest(
            sdkConfig = {
                userSession {
                    addListener { event ->
                        when (event) {
                            is UserSessionEvent.UserSessionActive -> newTypes.add("active:${event.userSessionId}")
                            is UserSessionEvent.UserSessionEnded -> newTypes.add("ended:${event.userSessionId}")
                        }
                    }
                }
            },
            preSdkStartAction = {
                embrace.addUserSessionListener(
                    object : UserSessionListener {
                        override fun onSessionStateEvent(event: SessionStateEvent) {
                            when (event) {
                                is SessionStateEvent.UserSessionActive -> oldObject.add("active:${event.userSessionId}")
                                is SessionStateEvent.UserSessionEnded -> oldObject.add("ended:${event.userSessionId}")
                            }
                        }
                    }
                )
                embrace.addUserSessionListener { event ->
                    when (event) {
                        is SessionStateEvent.UserSessionActive -> oldLambda.add("active:${event.userSessionId}")
                        is SessionStateEvent.UserSessionEnded -> oldLambda.add("ended:${event.userSessionId}")
                    }
                }
            },
            testCaseAction = {
                recordSession {
                    userSessionId = checkNotNull(embrace.currentUserSessionId)
                    embrace.endUserSession()
                }
            },
            assertAction = {
                val expected = listOf("active:$userSessionId", "ended:$userSessionId")
                listOf(newTypes, oldObject, oldLambda).forEach { events ->
                    assertEquals(expected, events.filter { it.endsWith(":$userSessionId") })
                }
            }
        )
    }

    @Test
    fun `deprecated addUserSessionListener works before and after start until removed`() {
        val preStartEvents = CopyOnWriteArrayList<SessionStateEvent>()
        val postStartEvents = CopyOnWriteArrayList<SessionStateEvent>()
        val removedEvents = CopyOnWriteArrayList<SessionStateEvent>()
        val preStartListener = UserSessionListener { preStartEvents.add(it) }
        val postStartListener = UserSessionListener { postStartEvents.add(it) }
        val removedPreStartListener = UserSessionListener { removedEvents.add(it) }
        lateinit var userSessionId: String
        lateinit var nextUserSessionId: String

        testRule.runTest(
            preSdkStartAction = {
                embrace.addUserSessionListener(preStartListener)
                embrace.addUserSessionListener(preStartListener)
                embrace.addUserSessionListener(removedPreStartListener)
                embrace.removeUserSessionListener(removedPreStartListener)
            },
            testCaseAction = {
                recordSession {
                    // the first user session is announced when the part starts; let that reach the listeners first
                    awaitUserSessionEvents()
                    embrace.addUserSessionListener(postStartListener)
                    embrace.addUserSessionListener(postStartListener)
                    userSessionId = checkNotNull(embrace.currentUserSessionId)
                    embrace.endUserSession()
                    nextUserSessionId = checkNotNull(embrace.currentUserSessionId)
                    awaitUserSessionEvents()
                    embrace.removeUserSessionListener(preStartListener)
                    embrace.removeUserSessionListener(postStartListener)
                    embrace.endUserSession()
                }
            },
            assertAction = {
                assertSingleUserSession(preStartEvents, userSessionId, nextUserSessionId)
                // registered once the user session was active, so it's only told of the changes after that
                assertEquals(
                    listOf("ended:$userSessionId", "active:$nextUserSessionId"),
                    postStartEvents.map {
                        val type = if (it is SessionStateEvent.UserSessionActive) "active" else "ended"
                        "$type:${it.userSessionId}"
                    },
                )
                assertTrue(removedEvents.isEmpty())
            }
        )
    }

    private fun assertSingleUserSession(
        events: List<SessionStateEvent>,
        userSessionId: String,
        nextUserSessionId: String,
    ) {
        val sessionEvents = events.filter { it.userSessionId == userSessionId }
        assertTrue(sessionEvents.first() is SessionStateEvent.UserSessionActive)
        assertEquals(1, sessionEvents.count { it is SessionStateEvent.UserSessionActive })
        assertEquals(1, sessionEvents.count { it is SessionStateEvent.UserSessionEnded })
        assertTrue(events.none { it is SessionStateEvent.UserSessionEnded && it.userSessionId == nextUserSessionId })
    }

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
