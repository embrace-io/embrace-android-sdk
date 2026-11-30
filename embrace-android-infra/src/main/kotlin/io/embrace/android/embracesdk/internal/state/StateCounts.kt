package io.embrace.android.embracesdk.internal.state

/**
 * Counter names for the things state capture rejects, skips or abandons, as reported through internal telemetry.
 */
object StateCounts {
    const val GLOBAL_LIMIT: String = "state_change"
    const val EVENT_LEFT_OUT: String = "state_change_event"
    const val UNDECLARED_UPDATE: String = "state_undeclared_update"
    const val DECLARATION_REFUSED: String = "state_declaration"
    const val TIME_OUT_OF_RANGE: String = "state_change_time"
    const val JOURNAL_STOPPED: String = "state_journal_stopped"
    const val JOURNAL_UNREAD: String = "state_journal_unread"
    const val UNEXPECTED_REPEAT: String = "state_repeat"

    /**
     * The name a state's own limit is counted under, which is the one its data source has always counted its limit under.
     */
    fun stateLimit(stateName: String): String = "${stateName}_state_data_source"
}
