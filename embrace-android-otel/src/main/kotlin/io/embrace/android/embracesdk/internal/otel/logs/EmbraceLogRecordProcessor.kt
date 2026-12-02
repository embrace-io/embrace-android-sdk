@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.otel.state.StateContextKeys
import io.embrace.android.embracesdk.internal.otel.state.StateOtelConfig
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.StateLogStamp
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import io.opentelemetry.kotlin.semconv.LogAttributes

/**
 * A [LogRecordProcessor] that adds the attributes Embrace requires on every log record, then exports it.
 *
 * When state capture is enabled it also adds the current state: a packed attribute on the stored copy and per-state attributes
 * on the record.
 */
internal class EmbraceLogRecordProcessor(
    private val uuidSource: UuidSource,
    private val metadataProvider: Provider<Map<String, String>>,
    private val logRecordExporter: StagedLogRecordExporter,
    private val sdkScopeName: String? = null,
    private val clock: Clock? = null,
    private val stateConfig: StateOtelConfig? = null,
) : LogRecordProcessor {

    override suspend fun forceFlush(): OperationResultCode = logRecordExporter.forceFlush()

    override fun onEmit(log: ReadWriteLogRecord, context: Context) {
        if (stateConfig != null && context.get(StateContextKeys.APP_ONLY_RECORD) == true) {
            exportToAppOnly(log)
            return
        }
        val attributes = log.attributes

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

        val givenTime = context.get(StateContextKeys.GIVEN_TIME) == true || isAppRecordGivenTime(log)
        if (stateConfig == null && !givenTime && !attributes.containsKey(StateAttributeKeys.OBSERVED_TIME)) {
            // exported on the calling thread: a crash log has to reach the sink before crash teardown
            // persists the payload and the process dies. See [InlineExporter].
            logRecordExporter.exportInline(listOf(log))
            return
        }
        exportStaged(log, attributes, context, givenTime)
    }

    /**
     * Stores Embrace's copy first, then writes the per-state attributes on the record whatever the store returned.
     */
    private fun exportStaged(
        log: ReadWriteLogRecord,
        attributes: Map<String, Any>,
        context: Context,
        givenTime: Boolean,
    ) {
        val extras = ArrayList<Attribute>(EXTRA_ATTRIBUTE_CAPACITY)
        if (givenTime) {
            extras.add(Attribute(StateAttributeKeys.OBSERVED_TIME, observedTimeNanos(log, context).toString()))
        }
        var stamp: StateLogStamp? = null
        if (stateConfig != null) {
            attributes.keys.filter(StateAttributeKeys::isReserved).forEach(log::removeAttribute)
            stamp = (context.get(StateContextKeys.LOG_STAMP) ?: StateLogStamp(stateConfig.snapshotSource.currentSnapshot(), emptySet()))
                .takeIf { it.snapshot.entries.isNotEmpty() }
            stamp?.let { extras.addPackedStamp(it) }
        }

        val converted = log.toEmbracePayload()
        val kept = converted.attributes?.filterNot { it.key == StateAttributeKeys.OBSERVED_TIME }.orEmpty()
        val result = logRecordExporter.storeEmbraceCopy(converted.copy(attributes = kept + extras))

        if (stamp != null && stateConfig?.hasAppLogReceivers == true) {
            log.writePlainStamp(stamp)
        }
        if (result == StoreDataResult.SUCCESS) {
            logRecordExporter.exportToAppExporters(listOf(log))
        }
    }

    private fun exportToAppOnly(log: ReadWriteLogRecord) {
        if (!log.attributes.containsKey(LogAttributes.LOG_RECORD_UID)) {
            log.setStringAttribute(LogAttributes.LOG_RECORD_UID, uuidSource.createUuid())
        }
        logRecordExporter.exportToAppExporters(listOf(log))
    }

    /**
     * App records count as timed when their timestamp is positive. SDK logs always carry a timestamp, so they use the context
     * flag instead.
     */
    private fun isAppRecordGivenTime(log: ReadWriteLogRecord): Boolean =
        sdkScopeName != null && (log.timestamp ?: 0) > 0 && log.instrumentationScopeInfo.name != sdkScopeName

    private fun observedTimeNanos(log: ReadWriteLogRecord, context: Context): Long =
        if (context.get(StateContextKeys.GIVEN_TIME) == true) {
            // TelemetryDestinationImpl wrote its clock reading into the observed time field
            log.observedTimestamp ?: 0
        } else {
            (clock?.now() ?: 0).millisToNanos()
        }

    private fun MutableList<Attribute>.addPackedStamp(stamp: StateLogStamp) {
        add(Attribute(StateAttributeKeys.PACKED, stamp.snapshot.packed))
        add(Attribute(StateAttributeKeys.SEQ, stamp.snapshot.seq.toString()))
        stamp.staleNames.forEach { name -> add(Attribute(StateAttributeKeys.STALE_PREFIX + name, true.toString())) }
    }

    // marks precede values so the record's attribute limit drops values first
    private fun ReadWriteLogRecord.writePlainStamp(stamp: StateLogStamp) {
        setLongAttribute(StateAttributeKeys.SEQ, stamp.snapshot.seq)
        stamp.staleNames.forEach { name -> setBooleanAttribute(StateAttributeKeys.STALE_PREFIX + name, true) }
        stamp.snapshot.plain.forEach { (key, value) -> setStringAttribute(key, value) }
    }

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
        const val EXTRA_ATTRIBUTE_CAPACITY = 4
    }
}
