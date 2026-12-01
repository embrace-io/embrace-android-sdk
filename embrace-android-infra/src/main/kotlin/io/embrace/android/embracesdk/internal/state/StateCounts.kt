package io.embrace.android.embracesdk.internal.state

/**
 * Names the SDK's own telemetry counts state capture makes.
 */
object StateCounts {
    const val STATE_LIMIT: String = "state_change_limit"
    const val GLOBAL_LIMIT: String = "state_global_change_limit"
    const val EVENT_LEFT_OUT: String = "state_change_event"
    const val UNDECLARED_UPDATE: String = "state_undeclared_update"
    const val DECLARATION_REFUSED: String = "state_declaration"
    const val TIME_REFUSED: String = "state_change_time"
    const val JOURNAL_STOPPED: String = "state_journal_stopped"
    const val JOURNAL_UNREAD: String = "state_journal_unread"
    const val REPEAT: String = "state_repeat"
    const val HOSTED_VALUE: String = "state_hosted_value"
}
