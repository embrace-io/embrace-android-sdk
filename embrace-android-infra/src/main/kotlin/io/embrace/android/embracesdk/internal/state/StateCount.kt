package io.embrace.android.embracesdk.internal.state

/**
 * Internal counters for data state capture v2 discards or truncates, reported through the SDK's applied-limit telemetry under [key].
 */
enum class StateCount(val key: String) {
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
