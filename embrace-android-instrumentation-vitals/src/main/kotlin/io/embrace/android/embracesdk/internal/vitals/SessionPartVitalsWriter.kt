package io.embrace.android.embracesdk.internal.vitals

import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateTracker
import io.embrace.android.embracesdk.semconv.EmbFrameCountsAttributes

/**
 * Writes the dropped and expected frames of each foreground session part on the part when it ends.
 */
internal class SessionPartVitalsWriter(
    private val collector: VitalsCollector,
    private val destination: TelemetryDestination,
    private val processStateTracker: ProcessStateTracker,
) {

    // Written when a part starts and read when it ends, on whichever thread changes the session part.
    @Volatile
    private var start = FrameCounts.ZERO

    @Volatile
    private var foreground = false

    /**
     * Starts counting frames for the new session part.
     */
    fun onSessionPartStart() {
        start = collector.frameCounts()
        // decided at the start, as by the time a part ends the process state may already be the next part's
        foreground = processStateTracker.getAppState() == ProcessState.Foreground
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
}
