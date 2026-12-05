package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.otel.logs.LogRecordInlineExporter
import io.embrace.android.embracesdk.internal.payload.Log
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import io.opentelemetry.kotlin.logging.model.ReadableLogRecord

class FakeLogRecordExporter : LogRecordExporter, LogRecordInlineExporter {

    val exportedLogs: MutableList<LogRecordData> = mutableListOf()
    val embraceCopies: MutableList<Log> = mutableListOf()
    val appOnlyLogs: MutableList<LogRecordData> = mutableListOf()
    var forceFlushCount: Int = 0
        private set
    var shutdownCount: Int = 0
        private set

    override fun exportInline(telemetry: List<LogRecordData>): OperationResultCode {
        exportedLogs += telemetry
        return OperationResultCode.Success
    }

    override fun exportInline(record: ReadWriteLogRecord, embraceCopy: Log, afterStore: () -> Unit): OperationResultCode {
        embraceCopies += embraceCopy
        afterStore()
        exportedLogs += record
        return OperationResultCode.Success
    }

    override fun exportToApp(record: ReadableLogRecord) {
        appOnlyLogs += record
    }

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
