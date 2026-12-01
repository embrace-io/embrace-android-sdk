@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.payload.toPayloadString
import io.embrace.android.embracesdk.internal.otel.state.log.LogMark
import io.embrace.android.embracesdk.internal.otel.state.log.logMark
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.state.StateKeys
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import io.opentelemetry.kotlin.semconv.LogAttributes

/**
 * A [LogRecordProcessor] that adds the attributes Embrace requires on every log record, then exports it.
 */
internal class EmbraceLogRecordProcessor(
    private val uuidSource: UuidSource,
    private val metadataProvider: Provider<Map<String, String>>,
    private val logRecordExporter: InlineExporter<LogRecordData>,
    private val nowNanos: () -> Long,
) : LogRecordProcessor {

    private val preparedExporter = logRecordExporter as? PreparedLogExporter

    override suspend fun forceFlush(): OperationResultCode = logRecordExporter.forceFlush()

    override fun onEmit(log: ReadWriteLogRecord, context: Context) {
        val attributes = log.attributes
        val mark = context.logMark()

        if (!attributes.containsKey(LogAttributes.LOG_RECORD_UID)) {
            log.setStringAttribute(LogAttributes.LOG_RECORD_UID, uuidSource.createUuid())
        }

        if (!attributes.ignoreCurrentProcessMetadata()) {
            // the experiment records attribute is reserved for the SDK, so any value found here should be erased.
            if (attributes.containsKey(EmbCommonAttributes.EMB_EXPERIMENTS)) {
                log.setStringAttribute(EmbCommonAttributes.EMB_EXPERIMENTS, "")
            }

            metadataProvider().forEach { (key, value) ->
                when {
                    // the reserved experiments value always wins, but only non-private logs carry it
                    key == EmbCommonAttributes.EMB_EXPERIMENTS -> {
                        if (!attributes.isPrivate()) {
                            log.setStringAttribute(key, value)
                        }
                    }
                    // never override what the instrumentation has already set. Telemetry that knows which
                    // session it belongs to - such as an app exit reported by a later process - sets the
                    // session attributes itself, and leaves them blank if the session it describes is unknown.
                    !attributes.containsKey(key) -> log.setStringAttribute(key, value)
                }
            }
        }

        // exported on the calling thread: a crash log has to reach the sink before crash teardown
        // persists the payload and the process dies. See [InlineExporter].
        export(log, mark)
    }

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success

    private fun export(log: ReadWriteLogRecord, mark: LogMark?) {
        val exporter = preparedExporter
        val attributes = log.attributes
        val observedNanos = observedTimeNanos(log, mark)
        val unchanged = observedNanos == null && !attributes.hasReservedKeys()

        if (exporter == null || unchanged) {
            logRecordExporter.exportInline(listOf(log))
            return
        }

        val sdkCopy = log.toEmbracePayload(sdkCopyAttributes(attributes, observedNanos))
        exporter.exportPrepared(log, sdkCopy)
    }

    private fun observedTimeNanos(log: ReadWriteLogRecord, mark: LogMark?): Long? = when {
        mark != null -> mark.observedTimeNanos.takeIf { mark.timeGiven }
        (log.timestamp ?: 0L) > 0L -> nowNanos()
        else -> null
    }

    private fun Map<String, Any>.hasReservedKeys(): Boolean =
        containsKey(StateKeys.OBSERVED_TIME)

    private fun sdkCopyAttributes(
        attributes: Map<String, Any>,
        observedNanos: Long?,
    ): List<Attribute> {
        val copy = ArrayList<Attribute>(attributes.size + 1)
        for ((key, value) in attributes) {
            if (key != StateKeys.OBSERVED_TIME) {
                copy.add(Attribute(key, value.toPayloadString()))
            }
        }
        if (observedNanos != null) {
            copy.add(Attribute(StateKeys.OBSERVED_TIME, observedNanos.toString()))
        }
        return copy
    }

    /**
     * Whether the record describes a process that has already died, in which case none of the current
     * metadata applies to it. A native crash is resurrected by a later process and carries the whole state of
     * the session that crashed - its session IDs, app state and session properties - so enriching it would
     * describe the wrong session entirely.
     */
    private fun Map<String, Any>.ignoreCurrentProcessMetadata(): Boolean =
        get(EmbType.System.NativeCrash.key) == EmbType.System.NativeCrash.value

    private fun Map<String, Any>.isPrivate(): Boolean =
        get(PrivateSpan.key) == PrivateSpan.value
}
