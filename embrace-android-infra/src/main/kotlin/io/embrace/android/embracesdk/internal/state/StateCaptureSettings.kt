package io.embrace.android.embracesdk.internal.state

/**
 * Settings for app state capture. Fixed when the SDK starts.
 *
 * @param enabled whether the recorder mode runs: depends on its remote switch, the per-state span switch, and multi-file persistence
 * @param processStartMs process start time on the SDK's clock. Reports timed before it are refused
 * @param counter counts what state capture refuses, omits or truncates
 */
class StateCaptureSettings(
    val enabled: Boolean,
    val processStartMs: Long,
    val counter: StateCounter = StateCounter.NONE,
) {
    companion object {
        val DISABLED: StateCaptureSettings = StateCaptureSettings(enabled = false, processStartMs = 0)
    }
}
