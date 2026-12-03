@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.state.StateAttributes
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
 * What Embrace is sent of a record is usually the record as it is. It differs in two cases, and then Embrace's copy is
 * stored first and the record goes to the app's exporters afterward. A record with an explicit timestamp records when it
 * was logged, on Embrace's copy alone. And where [stateStamp] is set, the two readers get state in different forms.
 */
internal class EmbraceLogRecordProcessor(
    private val uuidSource: UuidSource,
    private val metadataProvider: Provider<Map<String, String>>,
    private val logRecordExporter: LogRecordExport,
    private val clock: Clock,
    private val stateStamp: LogStateStamp? = null,
) : LogRecordProcessor {

    override suspend fun forceFlush(): OperationResultCode = logRecordExporter.forceFlush()

    override fun onEmit(log: ReadWriteLogRecord, context: Context) {
        val mark = SdkLogMark.from(context)
        val attributes = log.attributes
        val appReceiversOnly = mark != null && mark.appReceiversOnly

        // an app-only record carries attributes its producer does not control, so an id found on it is not trusted
        if (appReceiversOnly || !attributes.containsKey(LogAttributes.LOG_RECORD_UID)) {
            log.setStringAttribute(LogAttributes.LOG_RECORD_UID, uuidSource.createUuid())
        }

        if (appReceiversOnly) {
            // made for the app alone, so it gets nothing of what ties a log to this process's telemetry
            logRecordExporter.exportToApp(log)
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
        export(log, mark, attributes)
    }

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success

    private fun export(log: ReadWriteLogRecord, mark: SdkLogMark?, attributes: Map<String, Any>) {
        val observedTime = observedTimeOf(log, mark)
        val stamp = stateStamp
        val snapshot = stamp?.snapshotFor(mark)
        val reserved = reservedKeys(attributes, stamp != null)
        if (observedTime == null && snapshot == null && reserved.isEmpty()) {
            // nothing sets Embrace's copy apart from the record, so both readers are served from the record as it is
            logRecordExporter.exportInline(listOf(log))
            return
        }

        val added = ArrayList<Attribute>()
        observedTime?.let { added += Attribute(StateAttributes.OBSERVED_TIME, it) }
        val staleNames = stamp?.staleNamesFor(mark).orEmpty()
        if (stamp != null && snapshot != null) {
            stamp.addPacked(added, snapshot, staleNames)
        }
        val stored = logRecordExporter.storeEmbraceCopy(log.toEmbracePayload(leftOut = reserved, added = added))

        // not conditional on the store result: app processors further down the chain still need the plain attributes
        reserved.forEach { key ->
            if (key != StateAttributes.OBSERVED_TIME) {
                log.removeAttribute(key)
            }
        }
        if (stamp != null && snapshot != null) {
            stamp.writePlain(log, snapshot, staleNames)
        }
        if (stored == StoreDataResult.SUCCESS) {
            logRecordExporter.exportToApp(log)
        }
    }

    /**
     * When the record was logged, in nanoseconds as text, if its time is one a caller gave it. A record timed by the
     * SDK at creation needs no extra attribute, since both times are equal.
     *
     * For SDK logs the mark carries the explicit-time flag. A record an app made has a time only if the app
     * set one, and it is handled here as soon as it is made, so the clock is read now.
     */
    private fun observedTimeOf(log: ReadWriteLogRecord, mark: SdkLogMark?): String? = when {
        mark != null -> if (mark.givenTime) log.observedTimestamp?.toString() else null
        (log.timestamp ?: 0L) > 0L -> clock.now().millisToNanos().toString()
        else -> null
    }

    /**
     * The keys among [attributes] that are the SDK's alone to write on a log, so an app's value under one is not sent
     * to Embrace. The state stem is only the SDK's where state is stamped.
     */
    private fun reservedKeys(attributes: Map<String, Any>, stateStamped: Boolean): List<String> {
        var reserved: MutableList<String>? = null
        if (attributes.containsKey(StateAttributes.OBSERVED_TIME)) {
            reserved = mutableListOf(StateAttributes.OBSERVED_TIME)
        }
        if (stateStamped) {
            for (key in attributes.keys) {
                if (key.startsWith(StateAttributes.STEM)) {
                    reserved = (reserved ?: ArrayList()).also { it += key }
                }
            }
        }
        return reserved ?: emptyList()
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
