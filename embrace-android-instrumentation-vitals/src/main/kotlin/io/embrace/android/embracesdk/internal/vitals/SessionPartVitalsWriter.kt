package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateTracker
import io.embrace.android.embracesdk.internal.config.resolved.VitalsConfig
import io.embrace.android.embracesdk.semconv.EmbFrameCountsAttributes
import io.embrace.android.embracesdk.semconv.EmbVitalsConfigAttributes

/**
 * Writes the [reportThresholds] on each foreground session part when it starts, and the part's dropped and expected frames, counted
 * by the [collector], when it ends.
 */
internal class SessionPartVitalsWriter(
    private val collector: VitalsCollector,
    private val destination: TelemetryDestination,
    private val processStateTracker: ProcessStateTracker,
    // The report thresholds attribute's value, built once, as config doesn't change while the process runs.
    private val reportThresholds: String,
) {

    // Written when a part starts and read when it ends, on whichever thread changes the session part.
    @Volatile
    private var start = FrameCounts.ZERO

    @Volatile
    private var foreground = false

    /**
     * Starts counting frames for the new session part, and writes the report thresholds on it if it's a foreground part.
     */
    fun onSessionPartStart() {
        start = collector.frameCounts()
        // decided at the start, as by the time a part ends the process state may already be the next part's
        val foreground = processStateTracker.getAppState() == ProcessState.Foreground
        this.foreground = foreground
        if (foreground) {
            // written at the start, so that a snapshot or a crashed part carries them too
            destination.addSessionPartAttribute(EmbVitalsConfigAttributes.VITALS_REPORT_THRESHOLDS, reportThresholds)
        }
    }

    /**
     * Writes the ending session part's frame counts on it, if it's a foreground part.
     */
    fun onSessionPartEnd() {
        if (!foreground) {
            return
        }
        val counts = collector.frameCounts() - start
        // not through captureTelemetry, so this doesn't count against the vitals span limit
        destination.addSessionPartAttribute(EmbFrameCountsAttributes.SMOOTHNESS_DROPPED_FRAMES, counts.dropped)
        destination.addSessionPartAttribute(EmbFrameCountsAttributes.SMOOTHNESS_EXPECTED_FRAMES, counts.expected)
    }

    companion object {
        /**
         * Builds the report thresholds attribute's value, which is the threshold each vital reports a focal moment at, as
         * comma-delimited `key=value` pairs keyed by their remote config names. Interaction responsiveness is left out when it isn't
         * captured.
         */
        fun reportThresholds(config: VitalsConfig, responsivenessEnabled: Boolean): String = buildString {
            append("smoothness_report_dropped_frames_per_second=").append(config.smoothnessReportDroppedFramesPerSecond)
            if (responsivenessEnabled) {
                append(",interaction_responsiveness_report_ms=").append(config.interactionResponsivenessReportMs)
            }
        }
    }
}
