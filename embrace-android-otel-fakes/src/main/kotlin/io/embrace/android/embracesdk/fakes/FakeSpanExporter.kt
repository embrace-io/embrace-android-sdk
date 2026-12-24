package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class FakeSpanExporter : SpanExporter, InlineExporter<SpanData> {

    // the SDK exports on the thread that produced the telemetry, so exports can overlap
    val exportedSpans: MutableList<SpanData> = CopyOnWriteArrayList()
    private val exports = AtomicInteger(0)
    val exportCount: Int
        get() = exports.get()
    var forceFlushCount: Int = 0
        private set
    var shutdownCount: Int = 0
        private set

    override fun exportInline(telemetry: List<SpanData>): OperationResultCode {
        exports.incrementAndGet()
        exportedSpans += telemetry
        return OperationResultCode.Success
    }

    override suspend fun export(telemetry: List<SpanData>): OperationResultCode = exportInline(telemetry)

    override suspend fun forceFlush(): OperationResultCode {
        forceFlushCount++
        return OperationResultCode.Success
    }
    override suspend fun shutdown(): OperationResultCode {
        shutdownCount++
        return OperationResultCode.Success
    }
}
