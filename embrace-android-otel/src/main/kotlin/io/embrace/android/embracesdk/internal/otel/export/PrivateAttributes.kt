@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.otel.export

import io.embrace.android.embracesdk.internal.otel.sdk.EMBRACE_USAGE_ATTRIBUTE_NAME_PREFIX
import io.embrace.android.embracesdk.semconv.EmbTelemetryAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv

private const val EMBRACE_PRIVATE_ATTRIBUTE_NAME_PREFIX = "emb.private."

private val sdkTelemetryKeys: Set<String> = setOf(
    EmbTelemetryAttributes.EMB_IS_EMULATOR,
    EmbTelemetryAttributes.EMB_KOTLIN_ON_CLASSPATH,
    EmbTelemetryAttributes.EMB_OKHTTP3,
    EmbTelemetryAttributes.EMB_OKHTTP3_ON_CLASSPATH,
    EmbTelemetryAttributes.EMB_STORAGE_AVAILABLE,
    EmbTelemetryAttributes.EMB_STORAGE_USED,
)

/**
 * Returns these attributes without those private to Embrace, or the same instance if there are none.
 */
internal fun Map<String, Any>.withoutPrivateAttributes(): Map<String, Any> =
    if (keys.any(::isPrivateAttribute)) filterKeys { !isPrivateAttribute(it) } else this

private fun isPrivateAttribute(key: String): Boolean =
    key.startsWith(EMBRACE_PRIVATE_ATTRIBUTE_NAME_PREFIX) ||
        key.startsWith(EMBRACE_USAGE_ATTRIBUTE_NAME_PREFIX) ||
        key in sdkTelemetryKeys
