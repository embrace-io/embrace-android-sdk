package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.otel.state.StateProtectedReadWriteLogRecord
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * Wraps a [LogRecordProcessor] supplied by the SDK user so that it never sees log records that are private
 * to Embrace, sees nothing at all once [exportCheck] fails, and cannot mutate reserved app state attributes
 * when [stateV2Enabled] is true.
 */
internal class PrivateTelemetryFilteringLogRecordProcessor(
    private val delegate: LogRecordProcessor,
    private val stateV2Enabled: Boolean = false,
    private val exportCheck: () -> Boolean,
) : LogRecordProcessor by delegate {

    override fun onEmit(log: ReadWriteLogRecord, context: Context) {
        if (exportCheck() && !log.attributes.containsKey(PrivateSpan.key)) {
            val exposed = if (stateV2Enabled) StateProtectedReadWriteLogRecord(log) else log
            delegate.onEmit(exposed, context)
        }
    }
}
