package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord

/**
 * Wraps a [LogRecordProcessor] supplied by the SDK user so that it never sees log records that are private
 * to Embrace, and sees nothing at all once [exportCheck] fails. It sees each record with Embrace's limits applied,
 * as [limitedRecords] carries them, and the wrapper of the last of the app's processors, where [releasesView] is
 * set, releases that view.
 */
internal class PrivateTelemetryFilteringLogRecordProcessor(
    private val delegate: LogRecordProcessor,
    private val limitedRecords: LimitedLogRecordHandoff,
    private val releasesView: Boolean,
    private val exportCheck: () -> Boolean,
) : LogRecordProcessor by delegate {

    override fun onEmit(log: ReadWriteLogRecord, context: Context) {
        try {
            // read from the view: a private marker the limits dropped is not sent, as the exporters see it
            val view = limitedRecords.viewOf(log)
            if (exportCheck() && !view.attributes.containsKey(PrivateSpan.key)) {
                delegate.onEmit(view, context)
            }
        } finally {
            if (releasesView) {
                limitedRecords.release(log)
            }
        }
    }
}
