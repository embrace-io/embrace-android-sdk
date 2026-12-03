package io.embrace.android.embracesdk.internal.otel.config

import io.embrace.android.embracesdk.internal.state.StateSnapshotSource

/**
 * What the OpenTelemetry pipeline needs where state is captured through the state recorder: where logs and spans read
 * state from, and the rendering the app's config file asks for, if it asks for one.
 */
class OtelStateConfig(
    val source: StateSnapshotSource,
    val configuredRendering: String?,
)
