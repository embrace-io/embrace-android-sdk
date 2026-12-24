package io.embrace.android.embracesdk.internal.session.id

import io.embrace.android.embracesdk.fakes.FakeSessionOrchestrator
import io.embrace.android.embracesdk.fakes.FakeSessionPartTracker
import io.embrace.android.embracesdk.fakes.fakeSessionPartToken
import io.embrace.android.embracesdk.internal.session.UserSessionMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

internal class SessionIdsProviderImplTest {

    private lateinit var sessionOrchestrator: FakeSessionOrchestrator
    private lateinit var sessionPartTracker: FakeSessionPartTracker
    private lateinit var provider: SessionIdsProviderImpl

    @Before
    fun setUp() {
        sessionOrchestrator = FakeSessionOrchestrator()
        sessionPartTracker = FakeSessionPartTracker()
        provider = SessionIdsProviderImpl(
            sessionOrchestratorProvider = { sessionOrchestrator },
            sessionPartTracker = sessionPartTracker,
            backgroundActivityCaptureEnabled = true,
        )
    }

    @Test
    fun `returns empty strings when no active user session or session part`() {
        assertEquals("", provider.getCurrentSessionPartId())
        assertEquals("", provider.getCurrentUserSessionId())
        assertEquals(SessionIdsSnapshot(userSessionId = "", sessionPartId = ""), provider.getActiveSessionIds())
    }

    @Test
    fun `returns session part id when active session part exists`() {
        sessionPartTracker.currentSession = fakeSessionPartToken()
        assertEquals("fakeSessionPartId", provider.getCurrentSessionPartId())
    }

    @Test
    fun `getCurrentUserSessionId returns the orchestrator's active user session id`() {
        sessionOrchestrator.currentSession = UserSessionMetadata.Classified(
            startTimeMs = 1000L,
            userSessionId = "user-session-uuid",
            userSessionNumber = 1L,
            maxDurationSecs = 3600L,
            inactivityTimeoutSecs = 300L,
            partIndex = 1,
            lastActivityMs = 1000L,
            isBackgroundOnly = false,
        )
        assertEquals("user-session-uuid", provider.getCurrentUserSessionId())
    }

    @Test
    fun `getActiveSessionIds returns IDs from session parts tracker even if current session per the orchestrator differs`() {
        val token = fakeSessionPartToken()
        sessionPartTracker.currentSession = token
        sessionOrchestrator.currentSession = UserSessionMetadata.Classified(
            startTimeMs = token.startTime + 10_000L,
            userSessionId = "new-user-session",
            userSessionNumber = 2,
            maxDurationSecs = 3600L,
            inactivityTimeoutSecs = 300L,
            partIndex = token.userSessionPartIndex + 1,
            lastActivityMs = token.startTime + 10_000L,
            isBackgroundOnly = false,
        )
        assertEquals(SessionIdsSnapshot(token.userSessionId, token.sessionPartId), provider.getActiveSessionIds())
    }

    @Test
    fun `getActiveSessionIds returns the same instance on every call during the same session part`() {
        sessionPartTracker.currentSession = fakeSessionPartToken()

        val first = provider.getActiveSessionIds()
        val second = provider.getActiveSessionIds()

        assertSame(
            "every caller during the same session part should share one instance rather than each allocating its own",
            first,
            second,
        )
    }

    @Test
    fun `getActiveSessionIds returns a new instance once the session part changes`() {
        sessionPartTracker.currentSession = fakeSessionPartToken()
        val beforeChange = provider.getActiveSessionIds()

        sessionPartTracker.currentSession = fakeSessionPartToken().copy(sessionPartId = "a-different-session-part")
        val afterChange = provider.getActiveSessionIds()

        assertNotSame(beforeChange, afterChange)
        assertEquals("a-different-session-part", afterChange.sessionPartId)
    }

    @Test
    fun `getActiveSessionIds falls back to the user session id without a session part only when background capture is on`() {
        sessionPartTracker.currentSession = null
        sessionOrchestrator.currentSession = UserSessionMetadata.Classified(
            startTimeMs = 1000L,
            userSessionId = "user-session-uuid",
            userSessionNumber = 1L,
            maxDurationSecs = 3600L,
            inactivityTimeoutSecs = 300L,
            partIndex = 1,
            lastActivityMs = 1000L,
            isBackgroundOnly = false,
        )
        assertEquals(
            SessionIdsSnapshot(userSessionId = "user-session-uuid", sessionPartId = ""),
            provider.getActiveSessionIds(),
        )

        val captureOffProvider = SessionIdsProviderImpl(
            sessionOrchestratorProvider = { sessionOrchestrator },
            sessionPartTracker = sessionPartTracker,
            backgroundActivityCaptureEnabled = false,
        )
        assertEquals(SessionIdsSnapshot(userSessionId = "", sessionPartId = ""), captureOffProvider.getActiveSessionIds())
        // the user session itself is still active, and the public id reports it
        assertEquals("user-session-uuid", captureOffProvider.getCurrentUserSessionId())
    }
}
