package io.embrace.android.embracesdk.internal.state

/**
 * What [StateRecorder] found out about one update inside its critical section and has to count once the lock is released.
 * One constant per combination that can happen, so that no outcome is allocated per update.
 *
 * @param countName the count to track first, if any
 * @param stopped whether the journal stopped on the update, which is counted after [countName]
 * @param eventLeftOut whether the replay left the change's event out, which is counted last
 */
internal enum class UpdateOutcome(
    val countName: String? = null,
    val stopped: Boolean = false,
    val eventLeftOut: Boolean = false,
) {
    NONE,
    UNDECLARED(countName = StateCounts.UNDECLARED_UPDATE),
    REPEATED(countName = StateCounts.REPEAT),
    STATE_LIMITED(countName = StateCounts.STATE_LIMIT),
    STATE_LIMITED_AND_STOPPED(countName = StateCounts.STATE_LIMIT, stopped = true),
    GLOBALLY_LIMITED(countName = StateCounts.GLOBAL_LIMIT),
    GLOBALLY_LIMITED_AND_STOPPED(countName = StateCounts.GLOBAL_LIMIT, stopped = true),
    STOPPED(stopped = true),
    EVENT_LEFT_OUT(eventLeftOut = true),
    STOPPED_AND_EVENT_LEFT_OUT(stopped = true, eventLeftOut = true),
    ;

    companion object {

        fun listed(stopped: Boolean, eventLeftOut: Boolean): UpdateOutcome = when {
            stopped && eventLeftOut -> STOPPED_AND_EVENT_LEFT_OUT
            stopped -> STOPPED
            eventLeftOut -> EVENT_LEFT_OUT
            else -> NONE
        }
    }
}
