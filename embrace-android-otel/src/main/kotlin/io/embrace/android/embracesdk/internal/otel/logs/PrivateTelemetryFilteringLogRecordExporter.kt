package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.otel.export.withoutPrivateAttributes
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter

/**
 * Wraps a [LogRecordExporter] supplied by the SDK user so that it never sees log records or log attributes
 * that are private to Embrace.
 */
internal class PrivateTelemetryFilteringLogRecordExporter(
    private val delegate: LogRecordExporter,
) : LogRecordExporter by delegate {

    override suspend fun export(telemetry: List<LogRecordData>): OperationResultCode {
        val publicLogs = telemetry.mapNotNull { it.toPublicLog() }
        return if (publicLogs.isEmpty()) OperationResultCode.Success else delegate.export(publicLogs)
    }

    private fun LogRecordData.toPublicLog(): LogRecordData? {
        val original = attributes
        if (original.containsKey(PrivateSpan.key)) {
            return null
        }
        val filtered = original.withoutPrivateAttributes()
        return if (filtered === original) this else PublicLogRecordData(this, filtered)
    }

    private class PublicLogRecordData(
        delegate: LogRecordData,
        override val attributes: Map<String, Any>,
    ) : LogRecordData by delegate
}
