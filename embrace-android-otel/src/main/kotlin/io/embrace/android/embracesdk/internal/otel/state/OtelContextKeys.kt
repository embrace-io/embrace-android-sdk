package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.SdkLogMeta
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey

/**
 * Internal OpenTelemetry context keys used to carry SDK log metadata and per-span state links
 * without relying on mutable attributes or global maps.
 */
object OtelContextKeys {
    val SDK_LOG_META: ContextKey<SdkLogMeta> = createContextKey("embrace.sdk_log_meta")
    internal val SPAN_START_STATE_LINK: ContextKey<SpanStartStateLink> =
        createContextKey("embrace.span_start_state_link")
}

internal class SpanStartStateLink(
    val originalParentContext: Context,
    val startSnapshot: StateSnapshot?,
    val holder: SpanStateHolder?,
)
