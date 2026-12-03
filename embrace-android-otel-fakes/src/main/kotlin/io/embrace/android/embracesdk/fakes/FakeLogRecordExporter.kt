package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.otel.logs.LogRecordExport
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.payload.Log
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter

class FakeLogRecordExporter(
    var storeResult: StoreDataResult = StoreDataResult.SUCCESS,
) : LogRecordExporter, LogRecordExport {

    val exportedLogs: MutableList<LogRecordData> = mutableListOf()

    /** The copies stored for Embrace apart from the record they are of. */
    val embraceCopies: MutableList<Log> = mutableListOf()

    /** The records handed to the app's exporters alone. */
    val appOnlyLogs: MutableList<LogRecordData> = mutableListOf()
    var forceFlushCount: Int = 0
        private set
    var shutdownCount: Int = 0
        private set

    override fun exportInline(telemetry: List<LogRecordData>): OperationResultCode {
        exportedLogs += telemetry
        return OperationResultCode.Success
    }

    override fun storeEmbraceCopy(copy: Log): StoreDataResult {
        if (storeResult == StoreDataResult.SUCCESS) {
            embraceCopies += copy
        }
        return storeResult
    }

    override fun exportToApp(record: LogRecordData) {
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
