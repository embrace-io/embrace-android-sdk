@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.capture.experiment

import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv

internal class ExperimentTrackingServiceImpl(
    configService: ConfigService,
    private val telemetryService: InternalTelemetryService,
    private val telemetryDestination: TelemetryDestination,
) : ExperimentTrackingService {

    private val maxRecordCount = configService.config.experiment.maxCount
    private val maxIdLength = configService.config.experiment.maxIdLength
    private val maxVariantLength = configService.config.experiment.maxVariantLength

    // Guards records and their cached serialization, and is never held across an attribute write.
    private val recordsLock = Any()

    // Held from reading the records to writing them, so concurrent publishes cannot land an older snapshot last.
    // Separate from recordsLock so getRecords(), which every log record calls, never waits on an attribute write.
    // It is taken before recordsLock and never while recordsLock is held, so the two cannot deadlock.
    private val publishLock = Any()

    private val records = LinkedHashMap<RecordKey, ExperimentRecord>()
    private var cacheValid = false
    private var cachedRecords: String? = null

    override fun track(data: List<TrackedData>) = modifyAndPublish { trackRecords(data) }

    override fun untrack(kind: ExperimentKind, ids: List<String>, endTimeMs: Long) =
        modifyAndPublish {
            untrackRecords(kind, ids, endTimeMs)
        }

    override fun bulkModify(events: List<ExperimentApiCall>) =
        modifyAndPublish {
            var changed = false
            events.forEach { event ->
                val applied = when (event) {
                    is ExperimentApiCall.Track -> trackRecords(event.data)
                    is ExperimentApiCall.Untrack -> untrackRecords(event.kind, event.ids, event.endTimeMs)
                }
                if (applied) {
                    changed = true
                }
            }
            changed
        }

    override fun getRecords(): String? = synchronized(recordsLock) {
        if (!cacheValid) {
            cachedRecords = if (records.isEmpty()) {
                null
            } else {
                records.values.joinToString(";") { it.serialize() }
            }
            cacheValid = true
        }
        cachedRecords
    }

    /**
     * Must be called while holding [recordsLock]. Returns true if any record was added.
     */
    private fun trackRecords(data: List<TrackedData>): Boolean {
        var updated = false
        data.forEach { entry ->
            if (trackRecord(entry.toRecord())) {
                updated = true
            }
        }
        return updated
    }

    /**
     * Must be called while holding [recordsLock]. Returns true if the record was added.
     */
    private fun trackRecord(record: ExperimentRecord): Boolean {
        val key = RecordKey(record.kind, record.id)
        if (!isValid(record) || records.containsKey(key)) {
            return false
        }

        if (records.size >= maxRecordCount) {
            telemetryService.trackAppliedLimit("experiments", AppliedLimitType.Drop)
            return false
        }
        records[key] = record
        cacheValid = false
        return true
    }

    /**
     * Must be called while holding [recordsLock]. Returns true if any record was modified.
     */
    private fun untrackRecords(kind: ExperimentKind, ids: List<String>, endTimeMs: Long): Boolean {
        var updated = false
        ids.forEach { id ->
            if (untrackRecord(RecordKey(kind, id.stripWhitespace()), endTimeMs)) {
                updated = true
            }
        }
        return updated
    }

    /**
     * Must be called while holding [recordsLock]. Returns true if the given record was modified.
     */
    private fun untrackRecord(key: RecordKey, endTimeMs: Long): Boolean {
        val record = records[key]
        if (record == null || record.endTimeMs != null) {
            return false
        }
        records[key] = record.copy(endTimeMs = endTimeMs)
        cacheValid = false
        return true
    }

    /**
     * Runs [modify] while holding [recordsLock], then publishes the records outside it, under [publishLock], if it
     * reports that any changed.
     */
    private inline fun modifyAndPublish(modify: () -> Boolean) {
        val updated = synchronized(recordsLock) {
            modify()
        }
        if (updated) {
            publishRecords()
        }
    }

    private fun publishRecords() {
        synchronized(publishLock) {
            getRecords()?.let { value ->
                telemetryDestination.addSessionPartAttribute(EmbCommonAttributes.EMB_EXPERIMENTS, value)
            }
        }
    }

    private fun TrackedData.toRecord(): ExperimentRecord = ExperimentRecord(
        kind = kind,
        id = id.stripWhitespace(),
        variant = variant?.stripWhitespace()?.ifEmpty { null },
        startTimeMs = startTimeMs,
        endTimeMs = null,
    )

    private fun isValid(record: ExperimentRecord): Boolean {
        if (record.id.isEmpty() || record.id.length > maxIdLength) {
            return false
        }

        val variant = record.variant
        return (variant == null || variant.length <= maxVariantLength)
    }

    // Strips exactly the six ASCII whitespace code points (U+0009-U+000D and U+0020) from both ends. Deliberately
    // narrower than Char.isWhitespace(), which also matches code points the wire contract requires to be kept
    // (e.g. U+001C-U+001F, U+0085, U+00A0, U+3000).
    private fun String.stripWhitespace(): String = trim { it in '\u0009'..'\u000D' || it == ' ' }

    private data class RecordKey(
        val kind: ExperimentKind,
        val id: String,
    )
}
