@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.otel.state.OtelStateCapture
import io.embrace.android.embracesdk.internal.otel.state.isStateEvent
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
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
    private val sdkScopeName: String,
    private val stateCapture: OtelStateCapture? = null,
    private val nowNanos: () -> Long = { System.currentTimeMillis() * NANOS_PER_MILLI },
) : LogRecordProcessor {

    override suspend fun forceFlush(): OperationResultCode = logRecordExporter.forceFlush()

    override fun onEmit(log: ReadWriteLogRecord, context: Context) {
        val attributes = log.attributes

        if (!attributes.containsKey(LogAttributes.LOG_RECORD_UID)) {
            log.setStringAttribute(LogAttributes.LOG_RECORD_UID, uuidSource.createUuid())
        }

        val stampingExporter = logRecordExporter as? StampingLogExporter
        val capture = stateCapture
        if (capture != null && context.isStateEvent()) {
            // made for the app's own processors and exporters alone: no session ids, no stamp, and never Embrace's payload
            stampingExporter?.exportExternally(log)
            return
        }

        if (capture != null) {
            // the state stem is the SDK's: a value an app set under it is erased, as the reserved experiments value is,
            // and left out of Embrace's copy
            attributes.keys.filter(AppStateKeys::isReservedForState).forEach { log.setStringAttribute(it, "") }
        }

        val describesDeadProcess = attributes.ignoreCurrentProcessMetadata()
        if (!describesDeadProcess) {
            addCurrentProcessMetadata(log, attributes)
        }

        // exported on the calling thread: a crash log has to reach the sink before crash teardown
        // persists the payload and the process dies. See [InlineExporter].
        if (stampingExporter == null) {
            logRecordExporter.exportInline(listOf(log))
            return
        }
        val embraceAttributes = ArrayList<Pair<String, String>>(EMBRACE_ONLY_CAPACITY)
        loggedAtIfGivenATime(log, context)?.let { embraceAttributes.add(AppStateKeys.OBSERVED_TIME to it.toString()) }
        val plainStamp = capture?.let { stamp(it, log, attributes, describesDeadProcess, embraceAttributes) }
        stampingExporter.exportStamped(log, embraceAttributes, capture != null, plainStamp)
    }

    /**
     * Adds the metadata of this process that every log it makes about itself carries.
     */
    private fun addCurrentProcessMetadata(log: ReadWriteLogRecord, attributes: Map<String, Any>) {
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

    /**
     * Puts the packed stamp in [embraceAttributes] and returns an action that applies the plain stamp to the record, when
     * the log is stamped. A log about a dead process uses only that process's own record, never the current state.
     */
    private fun stamp(
        capture: OtelStateCapture,
        log: ReadWriteLogRecord,
        attributes: Map<String, Any>,
        describesDeadProcess: Boolean,
        embraceAttributes: MutableList<Pair<String, String>>,
    ): (() -> Unit)? {
        val snapshot: StateSnapshot
        val stale: List<String>
        when {
            describesDeadProcess -> {
                val partId = attributes[EmbSessionAttributes.EMB_SESSION_PART_ID] as? String
                val foreign = capture.deadProcessStamp(partId) ?: return null
                snapshot = foreign.snapshot
                stale = foreign.stale
            }
            attributes[EmbType.System.Exit.key] == EmbType.System.Exit.value -> return null
            else -> {
                snapshot = capture.reader.current()
                stale = emptyList()
            }
        }
        if (snapshot.isEmpty()) {
            return null
        }
        embraceAttributes.add(AppStateKeys.PACKED to snapshot.packed)
        embraceAttributes.add(AppStateKeys.SEQ to snapshot.seqAsText)
        stale.forEach { embraceAttributes.add(AppStateKeys.STALE + it to "true") }
        if (!capture.appReceivesLogs) {
            return null
        }
        return {
            log.setLongAttribute(AppStateKeys.SEQ, snapshot.seq)
            snapshot.writeValues(start = true, sink = log::setStringAttribute)
            stale.forEach { log.setBooleanAttribute(AppStateKeys.STALE + it, true) }
        }
    }

    /**
     * The moment the SDK took the log, by its own clock, for a log that was explicitly handed a timestamp. The SDK's own
     * logs say so in their context and use the reading taken as they were made, which is also their observed time. An
     * app's record counts when its timestamp is set, and gets a reading taken here, since the app may have chosen its own
     * observed time. The timestamp's value plays no part.
     */
    private fun loggedAtIfGivenATime(log: ReadWriteLogRecord, context: Context): Long? =
        if (log.instrumentationScopeInfo.name == sdkScopeName) {
            log.observedTimestamp?.takeIf { context.get(LogContextKeys.GIVEN_TIME) == true }
        } else {
            log.timestamp?.takeIf { it > 0 }?.let { nowNanos() }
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
        const val EMBRACE_ONLY_CAPACITY = 4
    }
}

private const val NANOS_PER_MILLI = 1_000_000L
