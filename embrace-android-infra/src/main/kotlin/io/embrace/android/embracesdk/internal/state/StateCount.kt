package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService

/**
 * Kinds of dropped or rejected state data, each tracked in internal telemetry as [telemetryName].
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

    /**
     * Adds one to this count. The call takes no lock, so it is safe wherever the counted thing happens.
     */
    fun countOn(telemetryService: InternalTelemetryService) {
        telemetryService.trackAppliedLimit(telemetryName, AppliedLimitType.DROP)
    }
}
