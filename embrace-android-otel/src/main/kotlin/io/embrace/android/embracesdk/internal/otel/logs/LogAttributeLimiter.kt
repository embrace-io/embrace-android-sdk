package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.config.instrumented.schema.OtelLimitsConfig
import io.embrace.android.embracesdk.internal.otel.config.getMaxTotalAttributeCount
import io.embrace.android.embracesdk.internal.otel.payload.toPayloadString
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.PropertyUtils
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import io.opentelemetry.kotlin.semconv.ExceptionAttributes

/**
 * Applies the attribute limits every log record gets as it is emitted, whichever API wrote it. The app's attributes are
 * capped by count and by key and value length, the SDK's attributes by count, and every stack trace by length. Every
 * limit applied is reported through [telemetryService].
 *
 * No limit changes the record: not every OpenTelemetry implementation can remove an attribute from it, or take one
 * past its own limit, so what a limit drops is collected in `removed` and what it writes in `written`, and the
 * processor exports the record, and shows it to the app's own log processors, with both applied.
 */
internal class LogAttributeLimiter(
    private val limits: OtelLimitsConfig,
    private val telemetryService: InternalTelemetryService,
) {

    /**
     * Caps the attributes named by [appKeys]: the first ones in the order of [appKeys] are kept, and their keys and
     * values are cut. A key that is cut to one the SDK already set is dropped, as the SDK's attribute wins; one cut to
     * the same key as another of the app's keeps the later value.
     */
    fun limitAppAttributes(
        log: ReadWriteLogRecord,
        attributes: Map<String, Any>,
        appKeys: Set<String>,
        removed: MutableSet<String>,
        written: MutableMap<String, Any>,
    ) {
        val maxCount = limits.getMaxCustomAttributeCount()
        // plain loops rather than collection operators: this runs for every log, and should allocate little for one
        // within its limits. The count is applied first, so a cut key only collides with a key that is kept.
        var kept = 0
        for (key in appKeys) {
            if (attributes[key] != null && ++kept > maxCount) {
                removed.add(key)
            }
        }
        val record = AppAttributeRecord(attributes, appKeys, removed, written)
        var collided = false
        // stops at the cap by count: a kept key cut to the name of a dropped one takes that name out of [removed]
        var limited = 0
        for (key in appKeys) {
            val value = attributes[key]
            if (value != null) {
                if (++limited > maxCount) {
                    break
                }
                collided = record.limit(key, value) || collided
            }
        }
        if (kept > maxCount) {
            telemetryService.trackAppliedLimit("${log.severityLabel()}_log", AppliedLimitType.TruncateAttributes)
        }
        if (collided) {
            telemetryService.trackAppliedLimit(LOG_ATTRIBUTE_KEY, AppliedLimitType.Drop)
        }
    }

    /**
     * Drops the SDK's attributes past its cap, keeping the first ones in the record's order, and returns how many of
     * them are kept.
     */
    fun limitSdkAttributes(attributes: Map<String, Any>, appKeys: Set<String>, removed: MutableSet<String>): Int {
        val maxCount = limits.getMaxSystemAttributeCount()
        var count = 0
        for (key in attributes.keys) {
            if (key in appKeys || key in removed) {
                continue
            }
            if (++count > maxCount) {
                removed.add(key)
            }
        }
        if (count > maxCount) {
            telemetryService.trackAppliedLimit(LOG_ATTRIBUTE, AppliedLimitType.Drop)
        }
        return minOf(count, maxCount)
    }

    /**
     * Whether the SDK may add another attribute to a record that holds [sdkAttributeCount] of its attributes.
     */
    fun canAddSdkAttribute(sdkAttributeCount: Int): Boolean = sdkAttributeCount < limits.getMaxSystemAttributeCount()

    /**
     * Whether a record of [attributeCount] attributes is within OpenTelemetry's own limit, so none was dropped there.
     */
    fun fitsOpenTelemetryLimit(attributeCount: Int): Boolean = attributeCount <= limits.getMaxTotalAttributeCount()

    fun trackDroppedSdkAttribute() {
        telemetryService.trackAppliedLimit(LOG_ATTRIBUTE, AppliedLimitType.Drop)
    }

    fun limitStacktrace(
        attributes: Map<String, Any>,
        removed: Set<String>,
        written: MutableMap<String, Any>,
    ) {
        if (ExceptionAttributes.EXCEPTION_STACKTRACE in removed) {
            return
        }
        val value = written[ExceptionAttributes.EXCEPTION_STACKTRACE]
            ?: attributes[ExceptionAttributes.EXCEPTION_STACKTRACE]
            ?: return
        val maxLength = limits.getMaxStacktraceLength()
        // a stack trace of another type is cut as its payload string, as other attribute values are
        val stringValue = value as? String ?: value.toPayloadString().orEmpty()
        val truncated = PropertyUtils.truncateStacktrace(stringValue, maxLength)
        if (truncated != stringValue) {
            written[ExceptionAttributes.EXCEPTION_STACKTRACE] = truncated
            telemetryService.trackAppliedLimit(LOG_ATTRIBUTE_VALUE, AppliedLimitType.TruncateString)
        }
    }

    /**
     * One record's app attributes as [limitAppAttributes] cuts them.
     */
    private inner class AppAttributeRecord(
        private val attributes: Map<String, Any>,
        private val appKeys: Set<String>,
        private val removed: MutableSet<String>,
        private val written: MutableMap<String, Any>,
    ) {

        /**
         * Cuts one attribute's key and value, and returns whether its cut key collided with another attribute.
         */
        fun limit(key: String, value: Any): Boolean {
            val newKey = truncateAndTrack(key, limits.getMaxCustomAttributeKeyLength(), LOG_ATTRIBUTE_KEY)
            val newValue = if (key == ExceptionAttributes.EXCEPTION_STACKTRACE) value else truncateValue(value)
            // a key another one was already cut to still writes its own value, as the later one
            if (newKey == key && newValue == value && key !in written) {
                return false
            }
            removed.add(key)
            val existing = newKey != key && isTaken(newKey)
            if (existing && newKey !in written && newKey !in appKeys) {
                // the SDK's attribute wins
                return true
            }
            written[newKey] = newValue
            removed.remove(newKey)
            return existing
        }

        private fun isTaken(key: String): Boolean = key in written || (key in attributes && key !in removed)
    }

    internal fun truncateValue(value: Any): Any {
        val maxLength = limits.getMaxCustomAttributeValueLength()
        if (value is String) {
            return truncateAndTrack(value, maxLength, LOG_ATTRIBUTE_VALUE)
        }
        val stringValue = value.toPayloadString().orEmpty()
        val truncated = truncateAndTrack(stringValue, maxLength, LOG_ATTRIBUTE_VALUE)
        return if (truncated == stringValue) value else truncated
    }

    internal fun truncateAndTrack(value: String, maxLength: Int, telemetryType: String): String {
        val truncated = PropertyUtils.truncate(value, maxLength)
        if (truncated != value) {
            telemetryService.trackAppliedLimit(telemetryType, AppliedLimitType.TruncateString)
        }
        return truncated
    }

    private fun ReadWriteLogRecord.severityLabel(): String {
        val name = severityNumber?.name.orEmpty()
        return when {
            name.startsWith("ERROR") || name.startsWith("FATAL") -> "error"
            name.startsWith("WARN") -> "warning"
            else -> "info"
        }
    }

    private companion object {
        const val LOG_ATTRIBUTE = "log_attribute"
        const val LOG_ATTRIBUTE_KEY = "log_attribute_key"
        const val LOG_ATTRIBUTE_VALUE = "log_attribute_value"
    }
}
