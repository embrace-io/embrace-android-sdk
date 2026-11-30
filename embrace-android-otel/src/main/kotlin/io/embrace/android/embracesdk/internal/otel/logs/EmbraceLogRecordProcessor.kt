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
     * The SDK clock. Without it no record can say when it was logged.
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
        export(log)
    }

    private fun export(log: ReadWriteLogRecord) {
        val exporter = stampingExporter
        if (exporter == null) {
            logRecordExporter.exportInline(listOf(log))
            return
        }
        val loggedAtNanos = loggedAtIfNotItsOwnTime(log)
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
     * The SDK clock's reading as [log] is handled here, if the time the log carries is another one. A record keeps the time of
     * what it describes, so this is the only thing that says when it was written, and it is read here, not taken from the
     * record, which an app can fill in as it likes.
     *
     * A record whose two times agree, and that was made no more than a tick of the clock ago, was not given a time: it carries
     * the reading its maker took, and the clock has only just moved past it.
     */
    private fun loggedAtIfNotItsOwnTime(log: ReadWriteLogRecord): Long? {
        val clock = sdkClock ?: return null
        val givenMs = (log.timestamp ?: return null) / NANOS_IN_MILLI
        val loggedAtMs = clock.now()
        if (givenMs == loggedAtMs) {
            return null
        }
        val madeAtMs = log.observedTimestamp?.let { it / NANOS_IN_MILLI }
        return if (madeAtMs == givenMs && loggedAtMs - givenMs == 1L) null else loggedAtMs * NANOS_IN_MILLI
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
