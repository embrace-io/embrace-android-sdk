package io.embrace.android.embracesdk.internal.state

/**
 * What state capture counts in the SDK's own telemetry as dropped, each under its own name.
 */
enum class StateDropCount(val telemetryName: String) {
    CHANGE_LIMIT("state_change_limit"),
    GLOBAL_CHANGE_LIMIT("state_global_change_limit"),
    CHANGE_EVENT("state_change_event"),
    UNDECLARED_UPDATE("state_undeclared_update"),
    DECLARATION("state_declaration"),
    CHANGE_TIME("state_change_time"),
    JOURNAL_STOPPED("state_journal_stopped"),
    JOURNAL_UNREAD("state_journal_unread"),
    REPEAT("state_repeat"),
    HOSTED_VALUE("state_hosted_value"),
}
