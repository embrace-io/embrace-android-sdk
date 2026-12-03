package io.embrace.android.embracesdk.internal.config

/**
 * Whether states are recorded through one recorder and a journal in this process. Its own switch is not enough: it
 * builds on state capture, on session parts being persisted as multiple files, and on the Kotlin OpenTelemetry
 * implementation, so all four must be enabled. None of the inputs changes after startup, so neither does the result.
 */
fun ConfigService.isStateCaptureV2Active(): Boolean =
    config.autoDataCapture.stateCaptureEnabled &&
        config.autoDataCapture.stateCaptureV2Enabled &&
        config.persistence.multiFileEnabled &&
        otelBehavior.shouldUseKotlinSdk()
