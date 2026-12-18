package io.embrace.android.embracesdk.internal.otel.sdk

import io.embrace.android.embracesdk.internal.arch.datasource.SpanEventImpl
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.config.instrumented.OtelLimitsConfigImpl
import io.embrace.android.embracesdk.internal.config.instrumented.schema.OtelLimitsConfig
import io.embrace.android.embracesdk.internal.limits.SPAN_EVENT_TELEMETRY_TYPE
import io.embrace.android.embracesdk.internal.limits.SpanLimits
import io.embrace.android.embracesdk.internal.limits.TelemetryLimitEnforcer
import io.embrace.android.embracesdk.internal.otel.config.getMaxTotalAttributeCount
import io.embrace.android.embracesdk.internal.otel.config.getMaxTotalEventCount
import io.embrace.android.embracesdk.internal.otel.config.getMaxTotalLinkCount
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

    /**
     * Whether Embrace's limits apply. Without them only OpenTelemetry's own limits apply, which is the case when the
     * SDK only exports to the app's own OpenTelemetry exporters.
     */
    fun limitsApply(): Boolean = !bypassValidation()

    fun maxCustomAttributeCount(): Int =
        countLimit(otelLimitsConfig.getMaxCustomAttributeCount(), otelLimitsConfig.getMaxTotalAttributeCount())

    fun maxSystemAttributeCount(): Int =
        countLimit(otelLimitsConfig.getMaxSystemAttributeCount(), otelLimitsConfig.getMaxTotalAttributeCount())

    fun maxTotalAttributeCount(): Int = otelLimitsConfig.getMaxTotalAttributeCount()

    fun maxCustomEventCount(): Int =
        countLimit(otelLimitsConfig.getMaxCustomEventCount(), otelLimitsConfig.getMaxTotalEventCount())

    fun maxSystemEventCount(): Int =
        countLimit(otelLimitsConfig.getMaxSystemEventCount(), otelLimitsConfig.getMaxTotalEventCount())

    fun maxCustomLinkCount(): Int =
        countLimit(otelLimitsConfig.getMaxCustomLinkCount(), otelLimitsConfig.getMaxTotalLinkCount())

    fun maxSystemLinkCount(): Int =
        countLimit(otelLimitsConfig.getMaxSystemLinkCount(), otelLimitsConfig.getMaxTotalLinkCount())

    fun truncateName(name: String, internal: Boolean): String = if (limitsApply()) {
        enforcer.truncateName(name, SpanLimits.of(internal).maxNameLength)
    } else {
        name
    }

    fun <T> truncateEvents(events: List<T>, internal: Boolean): List<T> = if (limitsApply()) {
        enforcer.capCount(events, SpanLimits.of(internal).maxEventCount, SPAN_EVENT_TELEMETRY_TYPE)
    } else {
        events
    }

    fun truncateAttributes(attributes: Map<String, Any>, internal: Boolean, countOverride: Int? = null): Map<String, Any> {
        if (!limitsApply()) {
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
        if (!limitsApply()) {
            return key to value.toAttributeValue()
        }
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
     * is always allowed, and as keys are stored as [truncateAttribute] leaves them, that form identifies an existing value.
     */
    fun hasCapacityForCustomAttribute(attributes: Map<String, Any>, key: String, internal: Boolean): Boolean =
        attributes.size < maxCustomAttributeCount() || attributes.containsKey(storedKey(key, internal))

    /**
     * Builds an event whose [sdkAttributes] come first and are capped apart from the caller's [attributes], so the
     * caller cannot crowd out what the SDK records. The SDK's value wins where both set a key.
     */
    fun createTruncatedSpanEvent(
        name: String,
        timestampMs: Long,
        internal: Boolean,
        attributes: Map<String, Any>,
        maxAttributeCount: Int = otelLimitsConfig.getMaxEventAttributeCount(),
        sdkAttributes: Map<String, Any> = emptyMap(),
    ): SpanEventImpl {
        if (sdkAttributes.isEmpty()) {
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
        val sdk = truncateAttributes(
            attributes = sdkAttributes,
            internal = internal,
            countOverride = otelLimitsConfig.getMaxSystemEventAttributeCount(),
        )
        val app = truncateAttributes(
            attributes = attributes.filterKeys { it !in sdkAttributes },
            internal = internal,
            countOverride = maxAttributeCount,
        )
        return SpanEventImpl(
            name = truncateName(name, internal),
            timestampNanos = timestampMs.millisToNanos(),
            attributes = sdk + app.filterKeys { it !in sdk },
        )
    }

    private fun storedKey(key: String, internal: Boolean): String = if (limitsApply()) {
        PropertyUtils.truncate(key, SpanLimits.of(internal).maxAttributeKeyLength)
    } else {
        key
    }

    private fun countLimit(limit: Int, openTelemetryLimit: Int): Int = if (limitsApply()) limit else openTelemetryLimit
}
