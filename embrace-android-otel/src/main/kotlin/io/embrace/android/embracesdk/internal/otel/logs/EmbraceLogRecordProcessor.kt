@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.payload.toPayloadString
import io.embrace.android.embracesdk.internal.otel.state.LogMark
import io.embrace.android.embracesdk.internal.otel.state.OtelStateSupport
import io.embrace.android.embracesdk.internal.otel.state.logMark
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.state.StateKeys
import io.embrace.android.embracesdk.internal.state.StateSnapshot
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
 *
 * With [stateSupport] present it also attaches state: the packed attribute and sequence go on the payload copy, and
 * per-state attributes go on the record when external log receivers are registered.
 */
internal class EmbraceLogRecordProcessor(
    private val uuidSource: UuidSource,
    private val metadataProvider: Provider<Map<String, String>>,
    private val logRecordExporter: InlineExporter<LogRecordData>,
    private val nowNanos: () -> Long,
    private val stateSupport: OtelStateSupport? = null,
) : LogRecordProcessor {

    private val preparedExporter = logRecordExporter as? PreparedLogExporter

    override suspend fun forceFlush(): OperationResultCode = logRecordExporter.forceFlush()

    override fun onEmit(log: ReadWriteLogRecord, context: Context) {
        val attributes = log.attributes
        val mark = context.logMark()

        // a record the SDK builds for the app's receivers alone can carry attributes it did not choose the keys of, and the id
        // is the SDK's to give there
        val appReceiversOnly = mark?.appReceiversOnly == true
        if (appReceiversOnly || !attributes.containsKey(LogAttributes.LOG_RECORD_UID)) {
            log.setStringAttribute(LogAttributes.LOG_RECORD_UID, uuidSource.createUuid())
        }

        if (appReceiversOnly) {
            preparedExporter?.exportToAppOnly(log)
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
        export(log, mark)
    }

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success

    private fun export(log: ReadWriteLogRecord, mark: LogMark?) {
        val exporter = preparedExporter
        val attributes = log.attributes
        val observedNanos = observedTimeNanos(log, mark)
        val snapshot = stateFor(attributes, mark)
        val unchanged = observedNanos == null && snapshot == null && !attributes.hasReservedKeys()

        if (exporter == null || unchanged) {
            logRecordExporter.exportInline(listOf(log))
            return
        }

        val stale = mark?.deadProcessState?.possiblyStale?.filter { snapshot?.valueOf(it) != null }.orEmpty()
        val sdkCopy = log.toEmbracePayload(sdkCopyAttributes(attributes, observedNanos, snapshot, stale))
        exporter.exportPrepared(log, sdkCopy) {
            if (stateSupport?.receivesLogs == true) {
                log.stampForAppReceivers(snapshot, stale)
            }
        }
    }

    /**
     * Value for `emb.observed_time_unix_nano`, or null to omit it. Non-null when [mark] says a timestamp was passed in, or,
     * for an unmarked record, when its timestamp is greater than zero.
     */
    private fun observedTimeNanos(log: ReadWriteLogRecord, mark: LogMark?): Long? = when {
        mark != null -> mark.observedTimeNanos.takeIf { mark.timeGiven }
        (log.timestamp ?: 0L) > 0L -> nowNanos()
        else -> null
    }

    /**
     * Picks the snapshot for this record. A record that reports on an earlier process only ever takes the snapshot handed to
     * it in [mark], and gets none if there is not one. Every other record takes the recorder's current snapshot.
     */
    private fun stateFor(attributes: Map<String, Any>, mark: LogMark?): StateSnapshot? {
        val support = stateSupport ?: return null
        val snapshot = if (attributes.describesAnotherProcess()) mark?.deadProcessState?.values else support.recorder.current()
        return snapshot?.takeIf { it.sequence > 0 && it.size > 0 }
    }

    /**
     * Whether the app set something under a key that only the SDK may write on the copy kept for Embrace's payload.
     */
    private fun Map<String, Any>.hasReservedKeys(): Boolean =
        containsKey(StateKeys.OBSERVED_TIME) || (stateSupport != null && keys.any(StateKeys::isReserved))

    private fun sdkCopyAttributes(
        attributes: Map<String, Any>,
        observedNanos: Long?,
        snapshot: StateSnapshot?,
        stale: List<String>,
    ): List<Attribute> {
        val copy = ArrayList<Attribute>(attributes.size + 3 + stale.size)
        val dropStem = stateSupport != null
        for ((key, value) in attributes) {
            if (key != StateKeys.OBSERVED_TIME && !(dropStem && StateKeys.isReserved(key))) {
                copy.add(Attribute(key, value.toPayloadString()))
            }
        }
        if (observedNanos != null) {
            copy.add(Attribute(StateKeys.OBSERVED_TIME, observedNanos.toString()))
        }
        if (snapshot != null) {
            copy.add(Attribute(StateKeys.PACKED, snapshot.packed()))
            copy.add(Attribute(StateKeys.SEQ, snapshot.sequence.toString()))
            for (name in stale) {
                copy.add(Attribute(StateKeys.STALE_PREFIX + name, "true"))
            }
        }
        return copy
    }

    /**
     * Removes every attribute with the reserved prefix that [this] record came with, then sets `emb.app.state.seq`, the
     * stale flags and one value attribute per state on it, in that order. A record keeps a limited number of attributes and
     * drops the ones set last, so a stale flag and a value's type are each set before the value they qualify.
     */
    private fun ReadWriteLogRecord.stampForAppReceivers(snapshot: StateSnapshot?, stale: List<String>) {
        for (key in attributes.keys.filter(StateKeys::isReserved)) {
            removeAttribute(key)
        }
        if (snapshot == null) {
            return
        }
        setLongAttribute(StateKeys.SEQ, snapshot.sequence)
        for (name in stale) {
            setBooleanAttribute(StateKeys.STALE_PREFIX + name, true)
        }
        for (i in 0 until snapshot.size) {
            val value = snapshot.valueAt(i)
            if (value.generated) {
                setStringAttribute(StateKeys.VALUE_TYPE_PREFIX + snapshot.nameAt(i), StateKeys.SYSTEM_VALUE_TYPE)
            }
            setStringAttribute(snapshot.valueKeyAt(i), value.text)
        }
    }

    /**
     * Whether the record describes a process that has already died, in which case none of the current
     * metadata applies to it. A native crash is resurrected by a later process and carries the whole state of
     * the session that crashed - its session IDs, app state and session properties - so enriching it would
     * describe the wrong session entirely.
     */
    private fun Map<String, Any>.ignoreCurrentProcessMetadata(): Boolean =
        get(EmbType.System.NativeCrash.key) == EmbType.System.NativeCrash.value

    /**
     * True for the two log types reported on behalf of a previous process (native crash, application exit info).
     */
    private fun Map<String, Any>.describesAnotherProcess(): Boolean {
        val type = get(EmbType.System.NativeCrash.key)
        return type == EmbType.System.NativeCrash.value || type == EmbType.System.Exit.value
    }

    private fun Map<String, Any>.isPrivate(): Boolean =
        get(PrivateSpan.key) == PrivateSpan.value
}
