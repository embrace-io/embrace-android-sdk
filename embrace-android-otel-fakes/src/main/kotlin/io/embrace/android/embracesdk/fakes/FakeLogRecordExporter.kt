package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.otel.logs.StagedLogRecordExporter
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.payload.Log
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.model.ReadableLogRecord

class FakeLogRecordExporter : LogRecordExporter, StagedLogRecordExporter {

    val exportedLogs: MutableList<LogRecordData> = mutableListOf()

    /**
     * Copies stored for Embrace through [storeEmbraceCopy].
     */
    val storedCopies: MutableList<Log> = mutableListOf()

    /**
     * Snapshots of the records handed to the app's exporters through [exportToAppExporters], taken as they were handed over.
     */
    val appExportedLogs: MutableList<LogRecordData> = mutableListOf()

    /**
     * Steps that were called, in order: "inline", "store" or "app".
     */
    val calls: MutableList<String> = mutableListOf()

    var storeResult: StoreDataResult? = StoreDataResult.SUCCESS

    var forceFlushCount: Int = 0
        private set
    var shutdownCount: Int = 0
        private set

    override fun exportInline(telemetry: List<LogRecordData>): OperationResultCode {
        calls += "inline"
        exportedLogs += telemetry
        return OperationResultCode.Success
    }

    override fun storeEmbraceCopy(copy: Log): StoreDataResult? {
        calls += "store"
        storedCopies += copy
        return storeResult
    }

    override fun exportToAppExporters(records: List<LogRecordData>) {
        calls += "app"
        appExportedLogs += records.map { (it as? ReadableLogRecord)?.toLogRecordData() ?: it }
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
