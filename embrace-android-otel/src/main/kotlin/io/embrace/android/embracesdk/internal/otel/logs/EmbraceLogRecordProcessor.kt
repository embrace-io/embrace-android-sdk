@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.otel.state.LogStateStamper
import io.embrace.android.embracesdk.internal.otel.state.isForStateEvent
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.state.StateAttributes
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

    /**
     * The SDK clock, read for a record that did not come from the SDK's own log call and has a time set.
     */
    private val sdkClock: Clock? = null,

    /**
     * Stamps each record with app state, where the newer state model is on.
     */
    private val stateStamper: LogStateStamper? = null,
) : LogRecordProcessor {

    private val stampingExporter: StampingLogExporter? = logRecordExporter as? StampingLogExporter

    override suspend fun forceFlush(): OperationResultCode = logRecordExporter.forceFlush()

    override fun onEmit(log: ReadWriteLogRecord, context: Context) {
        // read before anything can return early, so that what the log call noted for this record never outlives it
        val note = SdkTimedLog.slot()
        val noteKind = note[SdkTimedLog.KIND]
        val calledAtNanos = note[SdkTimedLog.CALLED_AT_NANOS]
        note[SdkTimedLog.KIND] = SdkTimedLog.NO_NOTE
        val attributes = log.attributes

        if (!attributes.containsKey(LogAttributes.LOG_RECORD_UID)) {
            log.setStringAttribute(LogAttributes.LOG_RECORD_UID, uuidSource.createUuid())
        }

        // a state event is made for the app's own log receivers alone: it gets nothing else and is never stored
        if (stateStamper != null && stampingExporter != null && context.isForStateEvent()) {
            stampingExporter.exportExternally(log)
            return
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
        export(log, noteKind, calledAtNanos)
    }

    private fun export(log: ReadWriteLogRecord, noteKind: Long, calledAtNanos: Long) {
        val exporter = stampingExporter
        if (exporter == null) {
            logRecordExporter.exportInline(listOf(log))
            return
        }
        val loggedAtNanos = loggedAtIfCallerTimed(log, noteKind, calledAtNanos)
        val stamper = stateStamper
        if (stamper == null) {
            if (loggedAtNanos == null) {
                logRecordExporter.exportInline(listOf(log))
            } else {
                exporter.exportInline(log, listOf(observedTimeAttribute(loggedAtNanos)), dropReserved = false) {}
            }
            return
        }

        val payloadOnly = ArrayList<Attribute>(PAYLOAD_ONLY_CAPACITY)
        if (loggedAtNanos != null) {
            payloadOnly.add(observedTimeAttribute(loggedAtNanos))
        }
        val stamp = stamper.stampFor(log.attributes)
        if (stamp != null) {
            stamper.addPackedForm(stamp, payloadOnly)
        }
        exporter.exportInline(log, payloadOnly, dropReserved = true) {
            stamper.addPlainForm(stamp, log)
        }
    }

    /**
     * Returns when [log] was logged, for a record whose time came from a caller, and null for any other record. The SDK's own
     * log call says which kind its record is and passes on the one clock reading it took, which is also the record's observed
     * time. A record from anywhere else counts when its time is set, and the clock is read for it here.
     */
    private fun loggedAtIfCallerTimed(log: ReadWriteLogRecord, noteKind: Long, calledAtNanos: Long): Long? = when {
        noteKind == SdkTimedLog.TIME_FILLED_IN -> null
        noteKind == SdkTimedLog.TIME_SUPPLIED -> calledAtNanos
        (log.timestamp ?: 0L) <= 0L -> null
        else -> sdkClock?.let { it.now() * NANOS_IN_MILLI }
    }

    private fun observedTimeAttribute(loggedAtNanos: Long) =
        Attribute(StateAttributes.OBSERVED_TIME, loggedAtNanos.toString())

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success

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

    private companion object {
        const val NANOS_IN_MILLI = 1_000_000L
        const val PAYLOAD_ONLY_CAPACITY = 4
    }
}
