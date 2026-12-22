@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.otel.export.InlineExporter
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.internal.utils.UuidSource
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import io.opentelemetry.kotlin.semconv.LogAttributes

/**
 * A [LogRecordProcessor] that applies Embrace's attribute limits to every log record and adds the attributes Embrace
 * requires, then exports it. Every live log passes here, whichever API wrote it, so this is the one place log
 * attribute limits are enforced. A record from [sdkLoggerName] names the app's attributes through [appAttributeKeys];
 * every attribute of a record from any other logger is the app's. A limit that fails is reported through
 * [errorHandler] and drops what it could not limit, never the record.
 */
internal class EmbraceLogRecordProcessor(
    private val uuidSource: UuidSource,
    private val metadataProvider: Provider<Map<String, String>>,
    private val logRecordExporter: InlineExporter<LogRecordData>,
    private val limiter: LogAttributeLimiter,
    private val appAttributeKeys: AppAttributeKeysHandoff,
    private val sdkLoggerName: String,
    private val bypassLimits: () -> Boolean,
    private val errorHandler: ErrorHandler,
    private val limitedRecords: LimitedLogRecordHandoff?,
) : LogRecordProcessor {

    override suspend fun forceFlush(): OperationResultCode = logRecordExporter.forceFlush()

    override fun onEmit(log: ReadWriteLogRecord, context: Context) {
        var applyLimits = true
        guardLimit { applyLimits = !bypassLimits() }
        // read once: an implementation may copy the attributes on every read
        val attributes = log.attributes
        // the SDK's own logger always hands over the app's keys, so a record without them is from a logger of the
        // app's that shares the SDK's name
        val handedOverKeys = if (log.instrumentationScopeInfo.name == sdkLoggerName) appAttributeKeys.take() else null
        val removed = HashSet<String>()
        val written = HashMap<String, Any>()
        var sdkAttributeCount = 0
        if (applyLimits) {
            val appKeys = handedOverKeys ?: attributes.keys
            // where the app's attributes cannot be held to their limits, none of them is sent
            guardLimit(
                onFailure = {
                    removed.addAll(appKeys)
                    removed.addAll(written.keys)
                    written.clear()
                },
            ) {
                limiter.limitAppAttributes(log, attributes, appKeys, removed, written)
            }
            // where the SDK's attributes cannot be counted, it adds none of its own
            guardLimit(onFailure = { sdkAttributeCount = Int.MAX_VALUE }) {
                sdkAttributeCount = limiter.limitSdkAttributes(attributes, appKeys, removed)
            }
            guardLimit(
                onFailure = {
                    removed.add(ExceptionAttributes.EXCEPTION_STACKTRACE)
                    written.remove(ExceptionAttributes.EXCEPTION_STACKTRACE)
                },
            ) {
                limiter.limitStacktrace(attributes, removed, written)
            }
        }
        val changedByLimits = removed.isNotEmpty() || written.isNotEmpty()
        val canAddSdkAttribute = {
            var canAdd = !applyLimits
            if (applyLimits) {
                guardLimit { canAdd = limiter.canAddSdkAttribute(sdkAttributeCount) }
            }
            canAdd.also { if (it) sdkAttributeCount++ }
        }
        if (addMetadata(log, attributes, removed, written, canAddSdkAttribute)) {
            guardLimit { limiter.trackDroppedSdkAttribute() }
        }
        // a record the limits changed is exported as the limited copy whether or not the metadata reached it
        val limited = changedByLimits || !metadataOnRecord(applyLimits, log, attributes.size, written)
        if (limited) {
            // the app's own log processors, where it has any, run after this one on the same record, and see it as it
            // is exported
            limitedRecords?.put(LimitedLogRecord(log, removed, written))
        }

        // exported on the calling thread: a crash log has to reach the sink before crash teardown
        // persists the payload and the process dies. See [InlineExporter].
        val exported = if (limited) LimitedLogRecordData(log.toLogRecordData(), removed, written) else log
        logRecordExporter.exportInline(listOf(exported))
    }

    /**
     * Whether the record goes out holding the metadata [addMetadata] wrote. An OpenTelemetry implementation may not
     * take an attribute past its own limit, so a record that may have reached it is checked, and one that cannot be
     * checked counts as not holding it. Without limits the record goes out as OpenTelemetry's own limit left it.
     */
    private fun metadataOnRecord(
        applyLimits: Boolean,
        log: ReadWriteLogRecord,
        initialAttributeCount: Int,
        written: Map<String, Any>,
    ): Boolean {
        if (!applyLimits) {
            return true
        }
        var onRecord = false
        guardLimit {
            onRecord = limiter.fitsOpenTelemetryLimit(initialAttributeCount + written.size) ||
                log.attributes.let { attributes -> written.all { attributes[it.key] == it.value } }
        }
        return onRecord
    }

    /**
     * Adds the attributes Embrace requires on every log record, each only where [canAdd] allows, recording each in
     * [written], and returns whether any was left out.
     */
    private fun addMetadata(
        log: ReadWriteLogRecord,
        attributes: Map<String, Any>,
        removed: Set<String>,
        written: MutableMap<String, Any>,
        canAdd: () -> Boolean,
    ): Boolean {
        // an attribute a limit removed is not sent, so it does not stand in for the SDK's own
        val has = { key: String -> attributes.containsKey(key) && key !in removed }
        var dropped = false
        val add = { key: String, value: String ->
            if (canAdd()) {
                log.setStringAttribute(key, value)
                written[key] = value
            } else {
                dropped = true
            }
        }

        if (!has(LogAttributes.LOG_RECORD_UID)) {
            add(LogAttributes.LOG_RECORD_UID, uuidSource.createUuid())
        }

        if (!attributes.ignoreCurrentProcessMetadata(removed)) {
            // the experiment records attribute is reserved for the SDK, so any value found here should be erased.
            if (has(EmbCommonAttributes.EMB_EXPERIMENTS)) {
                log.setStringAttribute(EmbCommonAttributes.EMB_EXPERIMENTS, "")
                written[EmbCommonAttributes.EMB_EXPERIMENTS] = ""
            }

            metadataProvider().forEach { (key, value) ->
                when {
                    // the reserved experiments value always wins, but only non-private logs carry it
                    key == EmbCommonAttributes.EMB_EXPERIMENTS && attributes.isPrivate(removed) -> Unit
                    // over the value erased above, it takes no more room than that value did
                    key == EmbCommonAttributes.EMB_EXPERIMENTS && has(key) -> {
                        log.setStringAttribute(key, value)
                        written[key] = value
                    }
                    key == EmbCommonAttributes.EMB_EXPERIMENTS -> add(key, value)
                    // never override what the instrumentation has already set. Telemetry that knows which
                    // session it belongs to - such as an app exit reported by a later process - sets the
                    // session attributes itself, and leaves them blank if the session it describes is unknown.
                    !has(key) -> add(key, value)
                }
            }
        }
        return dropped
    }

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success

    /**
     * Runs one limit, so a failure in it never loses the record: it is reported, and [onFailure] drops what could not
     * be limited.
     */
    private inline fun guardLimit(onFailure: () -> Unit = {}, action: () -> Unit) {
        val succeeded = errorHandler.guardSdkCode(SdkErrorType.SafeDataCaptureFail, false) {
            action()
            true
        }
        if (!succeeded) {
            onFailure()
        }
    }

    /**
     * Whether the record describes a process that has already died, in which case none of the current
     * metadata applies to it. A native crash is resurrected by a later process and carries the whole state of
     * the session that crashed - its session IDs, app state and session properties - so enriching it would
     * describe the wrong session entirely.
     */
    private fun Map<String, Any>.ignoreCurrentProcessMetadata(removed: Set<String>): Boolean =
        EmbType.System.NativeCrash.key !in removed && get(EmbType.System.NativeCrash.key) == EmbType.System.NativeCrash.value

    // a value a limit removed is not sent, so it does not mark the log as one
    private fun Map<String, Any>.isPrivate(removed: Set<String>): Boolean =
        PrivateSpan.key !in removed && get(PrivateSpan.key) == PrivateSpan.value
}
