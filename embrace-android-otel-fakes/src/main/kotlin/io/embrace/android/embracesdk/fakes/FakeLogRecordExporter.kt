package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.otel.logs.LogStamp
import io.embrace.android.embracesdk.internal.otel.logs.StampingLogExporter
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

class FakeLogRecordExporter : LogRecordExporter, StampingLogExporter {

    val exportedLogs: MutableList<LogRecordData> = mutableListOf()
    var forceFlushCount: Int = 0
        private set
    var shutdownCount: Int = 0
        private set

    override fun exportInline(telemetry: List<LogRecordData>): OperationResultCode {
        exportedLogs += telemetry
        return OperationResultCode.Success
    }

    override fun exportStamped(log: ReadWriteLogRecord, stamp: LogStamp): OperationResultCode {
        stamp.writeOnRecord(log)
        exportedLogs += log
        return OperationResultCode.Success
    }

    override fun exportToAppOnly(log: ReadWriteLogRecord): OperationResultCode {
        appOnlyLogs += log
        return OperationResultCode.Success
    }

    val appOnlyLogs: MutableList<LogRecordData> = mutableListOf()

    override suspend fun export(telemetry: List<LogRecordData>): OperationResultCode = exportInline(telemetry)

    override suspend fun shutdown(): OperationResultCode {
        shutdownCount++
        return OperationResultCode.Success
    }

    override suspend fun forceFlush(): OperationResultCode {
        forceFlushCount++
        return OperationResultCode.Success
    }
}
