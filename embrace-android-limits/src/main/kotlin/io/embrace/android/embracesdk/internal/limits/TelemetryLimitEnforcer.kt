package io.embrace.android.embracesdk.internal.limits

import io.embrace.android.embracesdk.internal.config.instrumented.OtelLimitsConfigImpl
import io.embrace.android.embracesdk.internal.config.instrumented.schema.OtelLimitsConfig
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.PropertyUtils

/**
 * Applies the upper bounds of captured telemetry, reporting every limit that
 * had to be applied via [InternalTelemetryService.trackAppliedLimit].
 *
 * @param exemptFromValueTruncation whether a key holds a stack trace, which is cut at the stack trace limit instead of
 * the value limit
 */
class TelemetryLimitEnforcer(
    val otelLimits: OtelLimitsConfig = OtelLimitsConfigImpl,
    private val telemetryService: InternalTelemetryService,
    private val exemptFromValueTruncation: (String) -> Boolean = { false },
    private val valueToString: (Any) -> String = Any::toString,
) {

    fun truncateName(name: String, maxLength: Int): String {
        val truncated = PropertyUtils.truncate(name, maxLength)
        if (truncated != name) {
            telemetryService.trackAppliedLimit(SPAN_NAME_TELEMETRY_TYPE, AppliedLimitType.TruncateString)
        }
        return truncated
    }

    fun truncateAttributes(
        attributes: Map<String, Any>,
        maxCount: Int,
        maxKeyLength: Int,
        maxValueLength: Int,
    ): Map<String, Any> {
        val truncatedEntries = attributes.entries.take(maxCount)
        if (truncatedEntries.size < attributes.size) {
            telemetryService.trackAppliedLimit(SPAN_ATTRIBUTE_TELEMETRY_TYPE, AppliedLimitType.TruncateAttributes)
        }
        val result = truncatedEntries.associate {
            truncateAttribute(
                key = it.key,
                value = it.value,
                maxKeyLength = maxKeyLength,
                maxValueLength = maxValueLength,
            )
        }
        if (result.size < truncatedEntries.size) {
            telemetryService.trackAppliedLimit(SPAN_ATTRIBUTE_KEY_TELEMETRY_TYPE, AppliedLimitType.Drop)
        }
        return result
    }

    fun truncateAttribute(key: String, value: Any, maxKeyLength: Int, maxValueLength: Int): Pair<String, Any> {
        val truncatedKey = PropertyUtils.truncate(key, maxKeyLength)
        if (truncatedKey != key) {
            telemetryService.trackAppliedLimit(SPAN_ATTRIBUTE_KEY_TELEMETRY_TYPE, AppliedLimitType.TruncateString)
        }

        val truncatedValue = if (exemptFromValueTruncation(key)) {
            // these keys hold stack traces: not held to the value limit, but cut by frame or by line at the stack trace
            // limit
            truncateStacktrace(value)
        } else {
            truncateValue(value, maxValueLength)
        }
        if (truncatedValue != value) {
            telemetryService.trackAppliedLimit(SPAN_ATTRIBUTE_VALUE_TELEMETRY_TYPE, AppliedLimitType.TruncateString)
        }

        return Pair(truncatedKey, truncatedValue)
    }

    private fun truncateStacktrace(value: Any): Any {
        val maxLength = otelLimits.getMaxStacktraceLength()
        if (value is String) {
            return PropertyUtils.truncateStacktrace(value, maxLength)
        }
        val stringValue = valueToString(value)
        return if (stringValue.length > maxLength) PropertyUtils.truncateStacktrace(stringValue, maxLength) else value
    }

    private fun truncateValue(value: Any, maxLength: Int): Any {
        if (value is String) {
            return PropertyUtils.truncate(value, maxLength)
        }
        val stringValue = valueToString(value)
        return if (stringValue.length > maxLength) PropertyUtils.truncate(stringValue, maxLength) else value
    }

    /**
     * Drops everything past the first [max] items, reporting the drop against [telemetryType].
     */
    fun <T> capCount(items: List<T>, max: Int, telemetryType: String): List<T> {
        val capped = items.take(max)
        if (capped.size < items.size) {
            telemetryService.trackAppliedLimit(telemetryType, AppliedLimitType.Drop)
        }
        return capped
    }
}

const val SPAN_EVENT_TELEMETRY_TYPE = "span_event"

private const val SPAN_NAME_TELEMETRY_TYPE = "span_name"
private const val SPAN_ATTRIBUTE_TELEMETRY_TYPE = "span_attribute"
private const val SPAN_ATTRIBUTE_KEY_TELEMETRY_TYPE = "span_attribute_key"
private const val SPAN_ATTRIBUTE_VALUE_TELEMETRY_TYPE = "span_attribute_value"
