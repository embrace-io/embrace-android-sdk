package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.returnIfConditionMet
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An app's own log exporter that keeps every record it is handed, with their Kotlin types, so a test can read what an app's
 * pipeline receives. Records arrive on the SDK's export threads, so reads wait for them.
 */
internal class RecordingAppLogExporter : LogRecordExporter {

    private val records = CopyOnWriteArrayList<LogRecordData>()

    override suspend fun export(telemetry: List<LogRecordData>): OperationResultCode {
        records.addAll(telemetry)
        return OperationResultCode.Success
    }

    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success

    fun all(): List<LogRecordData> = records.toList()

    /**
     * Waits until exactly [expectedCount] records match [filter], and returns them in the order they arrived.
     */
    fun await(expectedCount: Int, waitTimeMs: Int = 5000, filter: (LogRecordData) -> Boolean): List<LogRecordData> {
        val supplier = { records.filter(filter) }
        return returnIfConditionMet(
            desiredValueSupplier = supplier,
            waitTimeMs = waitTimeMs,
            dataProvider = supplier,
            condition = { it.size == expectedCount },
            errorMessageSupplier = { "Expected $expectedCount records, got ${supplier().size}" },
        )
    }
}
