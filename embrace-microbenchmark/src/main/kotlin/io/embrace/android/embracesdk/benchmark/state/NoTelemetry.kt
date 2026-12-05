package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService

/**
 * Keeps none of the SDK's telemetry about itself, which no measurement here reads.
 */
internal class NoTelemetry : InternalTelemetryService {
    override fun onPublicApiCalled(name: String) = Unit

    override fun logStorageTelemetry(storageTelemetry: Map<String, String>) = Unit

    override fun trackAppliedLimit(telemetryType: String, limitType: AppliedLimitType) = Unit

    override fun trackSlowCallback(name: String, durationMs: Long) = Unit

    override fun getAndClearTelemetryAttributes(): Map<String, String> = emptyMap()
}
