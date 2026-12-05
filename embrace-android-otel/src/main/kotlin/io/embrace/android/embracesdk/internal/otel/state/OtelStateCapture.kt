package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateRendering
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshotReader

/**
 * What the OpenTelemetry pipeline needs where state capture v2 runs: the recorder's snapshots, and the rendering an app's own receivers
 * are given, which is null where the app has none.
 */
class OtelStateCapture(
    val reader: StateSnapshotReader,
    val rendering: StateRendering?,
)
