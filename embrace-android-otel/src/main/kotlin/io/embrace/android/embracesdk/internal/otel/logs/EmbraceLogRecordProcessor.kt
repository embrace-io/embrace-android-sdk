@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.otel.state.OtelContextKeys
import io.embrace.android.embracesdk.internal.state.DeadProcessStateStamp
import io.embrace.android.embracesdk.internal.state.SdkLogKind
import io.embrace.android.embracesdk.internal.state.SdkLogMeta
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateSnapshotReader
import io.embrace.android.embracesdk.internal.state.StateV2Constants
import io.embrace.android.embracesdk.internal.state.StateValidation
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
 * A [LogRecordProcessor] that adds the attributes Embrace requires on every log record, stamps app
 * state in the reader-appropriate form, and exports it.
 */
internal class EmbraceLogRecordProcessor(
    private val uuidSource: UuidSource,
    private val metadataProvider: Provider<Map<String, String>>,
    private val logRecordExporter: InlineExporter<LogRecordData>,
    private val clock: Clock = Clock(System::currentTimeMillis),
    private val stateSnapshotReader: StateSnapshotReader? = null,
    private val hasCustomerLogReceivers: Boolean = false,
) : LogRecordProcessor {

    override suspend fun forceFlush(): OperationResultCode = logRecordExporter.forceFlush()

    override fun onEmit(log: ReadWriteLogRecord, context: Context) {
        val attributes = log.attributes
        if (!attributes.containsKey(LogAttributes.LOG_RECORD_UID)) {
            log.setStringAttribute(LogAttributes.LOG_RECORD_UID, uuidSource.createUuid())
        }

        val sdkMeta = context.get(OtelContextKeys.SDK_LOG_META)
        if (sdkMeta?.kind == SdkLogKind.STATE_REPLAY) {
            (logRecordExporter as? DefaultLogRecordExporter)?.exportToExternal(log)
            return
        }

        if (!attributes.ignoreCurrentProcessMetadata()) {
            applyCurrentProcessMetadata(log, attributes)
        }

        val observedTimeAttr = resolveObservedTimeAttr(log, sdkMeta)
        val defaultExporter = logRecordExporter as? DefaultLogRecordExporter
        if (defaultExporter != null) {
            exportThroughDefaultExporter(log, sdkMeta, observedTimeAttr, defaultExporter)
        } else {
            exportThroughFallbackExporter(log, sdkMeta)
        }
    }

    private fun applyCurrentProcessMetadata(log: ReadWriteLogRecord, attributes: Map<String, Any>) {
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
                // never override what the instrumentation has already set.
                !attributes.containsKey(key) -> log.setStringAttribute(key, value)
            }
        }
    }

    private fun exportThroughDefaultExporter(
        log: ReadWriteLogRecord,
        sdkMeta: SdkLogMeta?,
        observedTimeAttr: String?,
        defaultExporter: DefaultLogRecordExporter,
    ) {
        val stateReader = stateSnapshotReader
        val snapshot = resolveLiveSnapshot(stateReader, sdkMeta)
        val deadStamp = resolveDeadStamp(stateReader, sdkMeta)

        // Store Embrace's copy first (with packed state and observed time), then stamp plain
        // state onto the record for customer processors even if storing Embrace's copy failed.
        val stored = defaultExporter.storeForEmbrace(
            log = log,
            observedTimeAttr = observedTimeAttr,
            snapshot = snapshot,
            deadStamp = deadStamp,
            stripAppStateStem = stateReader != null,
        )

        if (stateReader != null && hasCustomerLogReceivers) {
            stampPlainForm(log, snapshot, deadStamp)
        }

        if (stored) {
            defaultExporter.exportToExternal(log)
        }
    }

    private fun exportThroughFallbackExporter(log: ReadWriteLogRecord, sdkMeta: SdkLogMeta?) {
        val stateReader = stateSnapshotReader
        if (stateReader != null && hasCustomerLogReceivers) {
            stampPlainForm(log, resolveLiveSnapshot(stateReader, sdkMeta), resolveDeadStamp(stateReader, sdkMeta))
        }
        logRecordExporter.exportInline(listOf(log))
    }

    private fun resolveLiveSnapshot(stateReader: StateSnapshotReader?, sdkMeta: SdkLogMeta?): StateSnapshot? {
        if (stateReader == null) {
            return null
        }
        return when (sdkMeta?.kind) {
            SdkLogKind.NATIVE_CRASH, SdkLogKind.APP_EXIT_INFO, SdkLogKind.STATE_REPLAY -> null
            SdkLogKind.NORMAL, null -> stateReader.currentSnapshot().takeIf { !it.isEmpty }
        }
    }

    private fun resolveDeadStamp(stateReader: StateSnapshotReader?, sdkMeta: SdkLogMeta?): DeadProcessStateStamp? {
        if (stateReader == null || sdkMeta?.kind != SdkLogKind.NATIVE_CRASH) {
            return null
        }
        return sdkMeta.deadProcessState?.takeIf { it.entries.isNotEmpty() }
    }

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success

    private fun resolveObservedTimeAttr(log: ReadWriteLogRecord, sdkMeta: SdkLogMeta?): String? {
        if (sdkMeta != null) {
            return if (sdkMeta.callerSuppliedTimestamp) {
                sdkMeta.observedTimeNanos.toString()
            } else {
                null
            }
        }
        val ts = log.timestamp ?: 0L
        return if (ts > 0L) {
            clock.now().millisToNanos().toString()
        } else {
            null
        }
    }

    private fun stampPlainForm(
        log: ReadWriteLogRecord,
        snapshot: StateSnapshot?,
        deadStamp: DeadProcessStateStamp?,
    ) {
        removeReservedAppStateAttributes(log)
        if (snapshot != null && !snapshot.isEmpty) {
            log.setLongAttribute(StateV2Constants.ATTR_SEQ, snapshot.seq)
            val entries = snapshot.entries
            for (i in entries.indices) {
                val entry = entries[i]
                if (entry.isSystem) {
                    log.setStringAttribute(entry.valueTypeKey, StateV2Constants.VALUE_TYPE_SYSTEM)
                }
                log.setStringAttribute(entry.valueKey, entry.value)
            }
        } else if (deadStamp != null && deadStamp.entries.isNotEmpty()) {
            log.setLongAttribute(StateV2Constants.ATTR_SEQ, deadStamp.seq)
            for (staleName in deadStamp.staleStates) {
                log.setBooleanAttribute("${StateV2Constants.PREFIX_STALE}$staleName", true)
            }
            val entries = deadStamp.entries
            for (i in entries.indices) {
                val entry = entries[i]
                if (entry.isSystem) {
                    log.setStringAttribute(entry.valueTypeKey, StateV2Constants.VALUE_TYPE_SYSTEM)
                }
                log.setStringAttribute(entry.valueKey, entry.value)
            }
        }
    }

    private fun removeReservedAppStateAttributes(log: ReadWriteLogRecord) {
        var toRemove: MutableList<String>? = null
        for (key in log.attributes.keys) {
            if (StateValidation.isReservedAppStateAttributeKey(key)) {
                val list = toRemove ?: ArrayList<String>().also { toRemove = it }
                list.add(key)
            }
        }
        toRemove?.forEach(log::removeAttribute)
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
