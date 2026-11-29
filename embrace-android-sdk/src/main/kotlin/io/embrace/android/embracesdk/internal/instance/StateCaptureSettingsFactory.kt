package io.embrace.android.embracesdk.internal.instance

import android.os.Build
import android.os.Process
import android.os.SystemClock
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.state.StateCaptureSettings
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.VersionChecker

/**
 * Reads once whether app state is captured by the recorder. This needs the app state switch, the state capture switch and
 * multi-file persistence all enabled.
 */
internal fun createStateCaptureSettings(
    configService: ConfigService,
    clock: Clock,
    sdkStartTimeMs: Long,
    versionChecker: VersionChecker,
    telemetryService: InternalTelemetryService,
): StateCaptureSettings {
    val config = configService.config
    val enabled = config.appState.enabled &&
        config.autoDataCapture.stateCaptureEnabled &&
        config.persistence.multiFileEnabled
    if (!enabled) {
        return StateCaptureSettings.DISABLED
    }
    return StateCaptureSettings(
        enabled = true,
        processStartMs = processStartTimeMs(clock, sdkStartTimeMs, versionChecker),
        counter = StateCounter { kind -> telemetryService.trackAppliedLimit(kind.telemetryName, AppliedLimitType.DROP) },
    )
}

/**
 * The process start time on the SDK's clock, or the SDK start time if the platform cannot provide it.
 */
private fun processStartTimeMs(clock: Clock, sdkStartTimeMs: Long, versionChecker: VersionChecker): Long {
    if (!versionChecker.isAtLeast(Build.VERSION_CODES.N)) {
        return sdkStartTimeMs
    }
    val sinceStartMs = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()
    return minOf(clock.now() - sinceStartMs.coerceAtLeast(0), sdkStartTimeMs)
}
