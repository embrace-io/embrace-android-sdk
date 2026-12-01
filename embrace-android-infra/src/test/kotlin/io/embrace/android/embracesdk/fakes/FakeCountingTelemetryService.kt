package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Counts what is reported to the SDK's own telemetry by type, safely from any thread.
 */
internal class FakeCountingTelemetryService : InternalTelemetryService {

    private val counts = ConcurrentHashMap<String, AtomicInteger>()

    fun count(name: String): Int = counts[name]?.get() ?: 0

    override fun trackAppliedLimit(telemetryType: String, limitType: AppliedLimitType) {
        counts.getOrPut(telemetryType) { AtomicInteger() }.incrementAndGet()
    }

    override fun onPublicApiCalled(name: String) = Unit
    override fun logStorageTelemetry(storageTelemetry: Map<String, String>) = Unit
    override fun trackSlowCallback(name: String, durationMs: Long) = Unit
    override fun getAndClearTelemetryAttributes(): Map<String, String> = emptyMap()
}
