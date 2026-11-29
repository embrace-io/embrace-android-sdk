package io.embrace.android.embracesdk.internal.state

/**
 * Counts, by kind, what state capture refuses, omits or truncates, for the SDK's own telemetry. These are not part of the change log.
 */
enum class StateCount(val telemetryName: String) {
    STATE_LIMIT("app_state_state_limit"),
    GLOBAL_LIMIT("app_state_global_limit"),
    EVENT_LEFT_OUT("app_state_event_left_out"),
    UNDECLARED_UPDATE("app_state_undeclared_update"),
    DECLARATION_REFUSED("app_state_declaration_refused"),
    TIME_REFUSED("app_state_time_refused"),
    JOURNAL_STOPPED("app_state_journal_stopped"),
    JOURNAL_UNREAD("app_state_journal_unread"),
    GUARD_REPEAT("app_state_guard_repeat"),
    PART_OVERLAP("app_state_part_overlap"),
}

fun interface StateCounter {
    fun count(kind: StateCount)

    companion object {
        val NONE: StateCounter = StateCounter { }
    }
}
