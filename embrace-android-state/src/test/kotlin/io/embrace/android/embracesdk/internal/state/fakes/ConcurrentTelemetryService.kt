package io.embrace.android.embracesdk.internal.state.fakes

import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Records applied limits from any number of threads, which the shared fake's plain list cannot.
 */
internal class ConcurrentTelemetryService : InternalTelemetryService {

    private val appliedLimits = ConcurrentLinkedQueue<String>()

    fun count(kind: StateCount): Int = appliedLimits.count { it == kind.telemetryName }

    fun total(): Int = appliedLimits.size

    override fun onPublicApiCalled(name: String) = Unit

    override fun logStorageTelemetry(storageTelemetry: Map<String, String>) = Unit

    override fun trackAppliedLimit(telemetryType: String, limitType: AppliedLimitType) {
        appliedLimits.add(telemetryType)
    }

    override fun trackSlowCallback(name: String, durationMs: Long) = Unit

    override fun getAndClearTelemetryAttributes(): Map<String, String> = emptyMap()
}
