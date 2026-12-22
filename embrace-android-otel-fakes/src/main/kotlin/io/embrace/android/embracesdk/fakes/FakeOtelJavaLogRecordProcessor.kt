package io.embrace.android.embracesdk.fakes

import io.opentelemetry.kotlin.aliases.OtelJavaCompletableResultCode
import io.opentelemetry.kotlin.aliases.OtelJavaContext
import io.opentelemetry.kotlin.aliases.OtelJavaLogRecordProcessor
import io.opentelemetry.kotlin.aliases.OtelJavaReadWriteLogRecord

class FakeOtelJavaLogRecordProcessor(
    private val onEmitAction: (OtelJavaReadWriteLogRecord) -> Unit = {},
) : OtelJavaLogRecordProcessor {

    var logCount: Int = 0

    override fun onEmit(context: OtelJavaContext, logRecord: OtelJavaReadWriteLogRecord) {
        logCount++
        onEmitAction(logRecord)
    }

    override fun forceFlush(): OtelJavaCompletableResultCode = OtelJavaCompletableResultCode.ofSuccess()

    override fun shutdown(): OtelJavaCompletableResultCode = OtelJavaCompletableResultCode.ofSuccess()
}
