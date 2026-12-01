package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import org.junit.Assert.assertEquals
import org.junit.Test

internal class TransitionTypeTest {

    @Test
    fun `END_MANUAL endAttributes`() {
        val attrs = TransitionType.EndManual.endAttributes
        assertEquals("1", attrs[EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART])
        assertEquals(
            EmbSessionAttributes.EmbUserSessionTerminationReasonValues.MANUAL,
            attrs[EmbSessionAttributes.EMB_USER_SESSION_TERMINATION_REASON],
        )
    }

    @Test
    fun `INACTIVITY_TIMEOUT endAttributes`() {
        val attrs = TransitionType.InactivityTimeout.endAttributes
        assertEquals("1", attrs[EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART])
        assertEquals(
            EmbSessionAttributes.EmbUserSessionTerminationReasonValues.INACTIVITY,
            attrs[EmbSessionAttributes.EMB_USER_SESSION_TERMINATION_REASON],
        )
    }

    @Test
    fun `INACTIVITY_FOREGROUND endAttributes`() {
        val attrs = TransitionType.InactivityForeground.endAttributes
        assertEquals("1", attrs[EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART])
        assertEquals(
            EmbSessionAttributes.EmbUserSessionTerminationReasonValues.INACTIVITY,
            attrs[EmbSessionAttributes.EMB_USER_SESSION_TERMINATION_REASON],
        )
    }

    @Test
    fun `MAX_DURATION endAttributes`() {
        val attrs = TransitionType.MaxDuration.endAttributes
        assertEquals("1", attrs[EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART])
        assertEquals(
            EmbSessionAttributes.EmbUserSessionTerminationReasonValues.MAX_DURATION_REACHED,
            attrs[EmbSessionAttributes.EMB_USER_SESSION_TERMINATION_REASON],
        )
    }

    @Test
    fun `BACKGROUND_ONLY_SESSION_END endAttributes`() {
        val attrs = TransitionType.BackgroundOnlySessionEnd.endAttributes
        assertEquals("1", attrs[EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART])
        assertEquals(
            EmbSessionAttributes.EmbUserSessionTerminationReasonValues.BACKGROUND_ONLY_USER_SESSION_FOREGROUNDED,
            attrs[EmbSessionAttributes.EMB_USER_SESSION_TERMINATION_REASON],
        )
    }

    @Test
    fun `non-final transition types have empty endAttributes`() {
        listOf(
            TransitionType.Initial,
            TransitionType.OnForeground,
            TransitionType.OnBackground,
            TransitionType.Crash,
        ).forEach { type ->
            assertEquals(emptyMap<String, String>(), type.endAttributes)
        }
    }

    @Test
    fun `validate post-transition end state for every relevant transition type and current state combination`() {
        // transitions that always leave the SDK in a specific state regardless of current state
        mapOf(
            TransitionType.OnForeground to ProcessState.Foreground,
            TransitionType.InactivityForeground to ProcessState.Foreground,
            TransitionType.BackgroundOnlySessionEnd to ProcessState.Foreground,
            TransitionType.OnBackground to ProcessState.Background,
            TransitionType.InactivityTimeout to ProcessState.Background,
        ).forEach { (type, expected) ->
            assertEquals(expected, type.postTransitionEndState(ProcessState.Foreground))
            assertEquals(expected, type.postTransitionEndState(ProcessState.Background))
        }

        // transitions that don't alter the current states
        listOf(
            TransitionType.Initial,
            TransitionType.EndManual,
            TransitionType.Crash,
            TransitionType.MaxDuration,
        ).forEach { type ->
            assertEquals(ProcessState.Foreground, type.postTransitionEndState(ProcessState.Foreground))
            assertEquals(ProcessState.Background, type.postTransitionEndState(ProcessState.Background))
        }
    }
}
