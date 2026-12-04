package io.embrace.android.embracesdk.internal.state

/**
 * Per-emit metadata attached to the OpenTelemetry context by the SDK's own log call sites.
 */
data class SdkLogMeta(
    val kind: SdkLogKind,
    val callerSuppliedTimestamp: Boolean,
    val observedTimeNanos: Long,
    val deadProcessState: DeadProcessStateStamp? = null,
)
