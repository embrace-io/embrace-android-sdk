@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.session.orchestrator

import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.session.LifeEventType
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes.EmbUserSessionTerminationReasonValues
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv

/**
 * The type of transition between session parts.
 */
enum class TransitionType(
    /**
     * The reason the active user session is terminated as a result of this transition, or null if this transition doesn't always terminate
     * the active user session.
     */
    val userSessionTerminationReason: String? = null,

    /**
     * The [ProcessState] the SDK will be in once this transition completes, or null if the transition doesn't change the [ProcessState]
     */
    private val nextProcessState: ProcessState? = null,
) {
    Initial,
    EndManual(
        userSessionTerminationReason = EmbUserSessionTerminationReasonValues.MANUAL,
    ),
    OnForeground(
        nextProcessState = ProcessState.Foreground,
    ),
    OnBackground(
        nextProcessState = ProcessState.Background,
    ),
    Crash,
    InactivityTimeout(
        userSessionTerminationReason = EmbUserSessionTerminationReasonValues.INACTIVITY,
        nextProcessState = ProcessState.Background,
    ),
    InactivityForeground(
        userSessionTerminationReason = EmbUserSessionTerminationReasonValues.INACTIVITY,
        nextProcessState = ProcessState.Foreground,
    ),
    MaxDuration(
        userSessionTerminationReason = EmbUserSessionTerminationReasonValues.MAX_DURATION_REACHED,
    ),
    BackgroundOnlySessionEnd(
        userSessionTerminationReason = EmbUserSessionTerminationReasonValues.BACKGROUND_ONLY_USER_SESSION_FOREGROUNDED,
        nextProcessState = ProcessState.Foreground,
    ),
    ;

    /**
     * True if this session part transition always terminates the active user session
     */
    val endsUserSession: Boolean
        get() = userSessionTerminationReason != null

    /**
     * Attributes added to the session parts span just before it ends.
     */
    val endAttributes: Map<String, String> by lazy {
        userSessionTerminationReason?.let { reason ->
            mapOf(
                EmbSessionAttributes.EMB_IS_FINAL_SESSION_PART to "1",
                EmbSessionAttributes.EMB_USER_SESSION_TERMINATION_REASON to reason,
            )
        } ?: emptyMap()
    }

    /**
     * The [ProcessState] the SDK will be in after transitioning into this stage, given the current state.
     */
    fun postTransitionEndState(currentState: ProcessState): ProcessState = nextProcessState ?: currentState

    /**
     * The [LifeEventType] that triggered this transition
     */
    fun lifeEventType(currentState: ProcessState): LifeEventType = when (this) {
        EndManual -> when (currentState) {
            ProcessState.Foreground -> LifeEventType.Manual
            else -> LifeEventType.BkgndManual
        }

        else -> when (currentState) {
            ProcessState.Foreground -> LifeEventType.State
            else -> LifeEventType.BkgndState
        }
    }
}
