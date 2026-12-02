package io.embrace.android.embracesdk.benchmark.state

import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter

/**
 * Stands in for an app's own log exporter, which changes what the SDK adds to each log, and drops what it is given.
 */
internal class DiscardingLogRecordExporter : LogRecordExporter {
    override suspend fun export(telemetry: List<LogRecordData>): OperationResultCode = OperationResultCode.Success

    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}
