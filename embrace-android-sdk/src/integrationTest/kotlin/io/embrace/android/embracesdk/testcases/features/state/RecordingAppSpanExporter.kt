package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.returnIfConditionMet
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An app's own span exporter that keeps every span it is handed, with their Kotlin types, so a test can read what an app's
 * pipeline receives. Spans arrive on the SDK's export threads, so reads wait for them.
 */
internal class RecordingAppSpanExporter : SpanExporter {

    private val spans = CopyOnWriteArrayList<SpanData>()

    override suspend fun export(telemetry: List<SpanData>): OperationResultCode {
        spans.addAll(telemetry)
        return OperationResultCode.Success
    }

    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success

    /**
     * Waits for the one span named [name] and returns it.
     */
    fun awaitSpan(name: String, waitTimeMs: Int = 5000): SpanData {
        val supplier = { spans.filter { it.name == name } }
        return returnIfConditionMet(
            desiredValueSupplier = { supplier().single() },
            waitTimeMs = waitTimeMs,
            dataProvider = supplier,
            condition = { it.size == 1 },
            errorMessageSupplier = { "Expected one span named $name, got ${supplier().size}" },
        )
    }
}
