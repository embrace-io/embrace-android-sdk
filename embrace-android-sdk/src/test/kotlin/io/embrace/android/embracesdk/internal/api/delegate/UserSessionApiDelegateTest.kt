package io.embrace.android.embracesdk.internal.api.delegate

import io.embrace.android.embracesdk.PropertyScope
import io.embrace.android.embracesdk.fakes.FakeSessionOrchestrator
import io.embrace.android.embracesdk.fakes.FakeUserSessionPropertiesService
import io.embrace.android.embracesdk.session.UserSessionEventListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class UserSessionApiDelegateTest {

    private lateinit var delegate: UserSessionApiDelegate
    private lateinit var sessionOrchestrator: FakeSessionOrchestrator
    private lateinit var userSessionPropertiesService: FakeUserSessionPropertiesService

    @Before
    fun setUp() {
        sessionOrchestrator = FakeSessionOrchestrator()
        userSessionPropertiesService = FakeUserSessionPropertiesService()
        delegate = UserSessionApiDelegate(
            userSessionPropertiesService = userSessionPropertiesService,
            sessionOrchestrator = sessionOrchestrator,
        )
    }

    @Test
    fun `add session property`() {
        delegate.addUserSessionProperty("test", "value", PropertyScope.UserSession)
        assertEquals("value", userSessionPropertiesService.props["test"])
    }

    @Test
    fun `remove session property`() {
        delegate.addUserSessionProperty("test", "value", PropertyScope.UserSession)
        delegate.removeUserSessionProperty("test")
        assertNull(userSessionPropertiesService.props["test"])
    }

    @Test
    fun `end session`() {
        delegate.endUserSession()
        assertEquals(1, sessionOrchestrator.manualEndCount)
    }

    @Test
    fun `remove user session listener unregisters the same instance despite wrapping`() {
        val listener = UserSessionEventListener { }
        sessionOrchestrator.addUserSessionListener(UserSessionEventListenerAdapter(listener))
        delegate.removeUserSessionEventListener(UserSessionEventListener { })
        assertEquals(1, sessionOrchestrator.userSessionListeners.size)

        delegate.removeUserSessionEventListener(listener)
        assertTrue(sessionOrchestrator.userSessionListeners.isEmpty())
    }

    @Suppress("DEPRECATION")
    @Test
    fun `remove deprecated user session listener unregisters the same instance despite wrapping`() {
        val listener = io.embrace.android.embracesdk.UserSessionListener { }
        sessionOrchestrator.addUserSessionListener(UserSessionListenerAdapter(listener))
        delegate.removeUserSessionListener(io.embrace.android.embracesdk.UserSessionListener { })
        assertEquals(1, sessionOrchestrator.userSessionListeners.size)

        delegate.removeUserSessionListener(listener)
        assertTrue(sessionOrchestrator.userSessionListeners.isEmpty())
    }
}
