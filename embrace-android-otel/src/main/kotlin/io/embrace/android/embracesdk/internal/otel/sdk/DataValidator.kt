package io.embrace.android.embracesdk.internal.otel.sdk

import io.embrace.android.embracesdk.internal.arch.datasource.SpanEventImpl
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.config.instrumented.OtelLimitsConfigImpl
import io.embrace.android.embracesdk.internal.config.instrumented.schema.OtelLimitsConfig
import io.embrace.android.embracesdk.internal.limits.SPAN_EVENT_TELEMETRY_TYPE
import io.embrace.android.embracesdk.internal.limits.SpanLimits
import io.embrace.android.embracesdk.internal.limits.TelemetryLimitEnforcer
import io.embrace.android.embracesdk.internal.otel.payload.toPayloadString
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.PropertyUtils

/**
 * Used to validate limits and restrictions at instrumentation time imposed by Embrace before telemetry is recorded
 */
class DataValidator(
    val otelLimitsConfig: OtelLimitsConfig = OtelLimitsConfigImpl,
    private val bypassValidation: (() -> Boolean) = { false },
    telemetryService: InternalTelemetryService,
) {
    private val enforcer = TelemetryLimitEnforcer(
        otelLimits = otelLimitsConfig,
        telemetryService = telemetryService,
        exemptFromValueTruncation = String::isValidLongValueAttribute,
        valueToString = { it.toPayloadString().orEmpty() },
    )

    fun truncateName(name: String, internal: Boolean): String =
        enforcer.truncateName(name, SpanLimits.of(internal).maxNameLength)

    fun <T> truncateEvents(events: List<T>, internal: Boolean): List<T> = if (internal || !bypassValidation()) {
        enforcer.capCount(events, SpanLimits.of(internal).maxEventCount, SPAN_EVENT_TELEMETRY_TYPE)
    } else {
        events
    }

    fun truncateAttributes(attributes: Map<String, Any>, internal: Boolean, countOverride: Int? = null): Map<String, Any> {
        if (!internal && bypassValidation()) {
            return attributes.toAttributeValues()
        }
        val limits = SpanLimits.of(internal)
        return enforcer.truncateAttributes(
            attributes = attributes.toAttributeValues(),
            maxCount = countOverride ?: limits.maxAttributeCount,
            maxKeyLength = limits.maxAttributeKeyLength,
            maxValueLength = limits.maxAttributeValueLength,
        )
    }

    fun truncateAttribute(key: String, value: Any, internal: Boolean): Pair<String, Any> {
        val limits = SpanLimits.of(internal)
        return enforcer.truncateAttribute(
            key = key,
            value = value.toAttributeValue(),
            maxKeyLength = limits.maxAttributeKeyLength,
            maxValueLength = limits.maxAttributeValueLength,
        )
    }

    /**
     * Whether [key] can be written to [attributes] without exceeding the custom attribute limit. Replacing an existing value
     * is always allowed, and as keys are stored truncated, the truncated form is what identifies an existing value.
     */
    fun hasCapacityForCustomAttribute(attributes: Map<String, Any>, key: String, internal: Boolean): Boolean =
        attributes.size < otelLimitsConfig.getMaxCustomAttributeCount() ||
            attributes.containsKey(PropertyUtils.truncate(key, SpanLimits.of(internal).maxAttributeKeyLength))

    fun createTruncatedSpanEvent(
        name: String,
        timestampMs: Long,
        internal: Boolean,
        attributes: Map<String, Any>,
        maxAttributeCount: Int = otelLimitsConfig.getMaxEventAttributeCount(),
    ): SpanEventImpl {
        return SpanEventImpl(
            name = truncateName(name, internal),
            timestampNanos = timestampMs.millisToNanos(),
            attributes = truncateAttributes(
                attributes = attributes,
                internal = internal,
                countOverride = maxAttributeCount,
            ),
        )
    }
}
