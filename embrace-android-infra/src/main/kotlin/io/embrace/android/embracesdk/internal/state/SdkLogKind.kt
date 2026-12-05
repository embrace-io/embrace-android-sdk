package io.embrace.android.embracesdk.internal.state

/**
 * Identifies SDK-originated log records in the OpenTelemetry context so processors do not rely on
 * mutable attributes or logger scope names.
 */
enum class SdkLogKind {
    NORMAL,
    NATIVE_CRASH,
    APP_EXIT_INFO,
    STATE_REPLAY,
}
