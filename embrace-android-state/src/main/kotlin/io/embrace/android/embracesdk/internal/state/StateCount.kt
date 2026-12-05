package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService

/**
 * The kinds of thing state capture rejects, omits or truncates, each tallied in the SDK's internal telemetry
 * under [telemetryName].
 */
enum class StateCount(val telemetryName: String) {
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
    ;

    fun track(telemetry: InternalTelemetryService) {
        telemetry.trackAppliedLimit(telemetryName, AppliedLimitType.DROP)
    }
}
