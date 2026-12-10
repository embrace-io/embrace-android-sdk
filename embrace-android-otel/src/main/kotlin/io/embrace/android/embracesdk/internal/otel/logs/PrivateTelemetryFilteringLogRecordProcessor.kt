package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.otel.state.StemGuardedLogRecord
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * Wraps a [LogRecordProcessor] supplied by the SDK user so that it never sees log records that are private
 * to Embrace, and sees nothing at all once [exportCheck] fails.
 */
internal class PrivateTelemetryFilteringLogRecordProcessor(
    private val delegate: LogRecordProcessor,
    private val guardStateStem: Boolean,
    private val exportCheck: () -> Boolean,
) : LogRecordProcessor by delegate {

    override fun onEmit(log: ReadWriteLogRecord, context: Context) {
        if (exportCheck() && !log.attributes.containsKey(PrivateSpan.key)) {
            delegate.onEmit(if (guardStateStem) StemGuardedLogRecord(log) else log, context)
        }
    }
}
