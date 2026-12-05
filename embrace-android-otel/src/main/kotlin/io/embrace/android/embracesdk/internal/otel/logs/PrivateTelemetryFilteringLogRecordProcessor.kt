package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * Wraps a [LogRecordProcessor] supplied by the SDK user so that it never sees log records that are private
 * to Embrace, and sees nothing at all once [exportCheck] fails. Where [refuseStateStem], it is handed a record that refuses any write
 * under the stem of state's keys.
 */
internal class PrivateTelemetryFilteringLogRecordProcessor(
    private val delegate: LogRecordProcessor,
    private val refuseStateStem: Boolean,
    private val exportCheck: () -> Boolean,
) : LogRecordProcessor by delegate {

    override fun onEmit(log: ReadWriteLogRecord, context: Context) {
        if (exportCheck() && !log.attributes.containsKey(PrivateSpan.key)) {
            delegate.onEmit(if (refuseStateStem) StemGuardedLogRecord(log) else log, context)
        }
    }
}
