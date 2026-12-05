package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService

/**
 * Records one [count] alongside the SDK's other applied-limit counters. Acquires no SDK lock itself.
 */
fun InternalTelemetryService.countState(count: StateCount) {
    trackAppliedLimit(count.key, AppliedLimitType.DROP)
}
