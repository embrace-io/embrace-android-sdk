package io.embrace.android.embracesdk.internal.vitals

import android.hardware.display.DisplayManager
import android.os.Handler
import android.view.Display
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.utils.VersionChecker

/**
 * Keeps the [frameMetricsStrategy]'s jank budget in step with the default display's refresh rate. A refresh rate that can't be
 * read, or isn't positive, is treated as 60Hz.
 */
internal class DisplayRefreshRateTracker(
    // Null when the display service is unavailable, in which case the budget stays at 60Hz.
    private val displayManager: DisplayManager?,
    private val errorHandler: ErrorHandler,
    jankHeuristicMultiplier: Double,
    versionChecker: VersionChecker,
) : DisplayManager.DisplayListener, AutoCloseable {

    /**
     * Extracts each frame's jank against the display's current refresh interval.
     */
    val frameMetricsStrategy: FrameMetricsStrategy = FrameMetricsStrategy.create(
        refreshIntervalNanos = refreshIntervalNanos(),
        jankHeuristicMultiplier = jankHeuristicMultiplier,
        versionChecker = versionChecker,
    )

    /**
     * Starts passing refresh-rate changes to the strategy. Changes arrive on [handler], which should be the handler that frame
     * metrics are read on.
     */
    fun subscribe(handler: Handler) {
        displayManager?.registerDisplayListener(this, handler)
    }

    /**
     * Stops passing refresh-rate changes to the strategy.
     */
    override fun close() {
        displayManager?.unregisterDisplayListener(this)
    }

    override fun onDisplayChanged(displayId: Int) {
        if (displayId == Display.DEFAULT_DISPLAY) {
            frameMetricsStrategy.onRefreshIntervalChanged(refreshIntervalNanos())
        }
    }

    override fun onDisplayAdded(displayId: Int) {}

    override fun onDisplayRemoved(displayId: Int) {}

    private fun refreshIntervalNanos(): Long {
        val refreshRate = errorHandler.guardSdkCode(SdkErrorType.Ignored, FALLBACK_REFRESH_RATE) {
            displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.refreshRate ?: FALLBACK_REFRESH_RATE
        }
        val rate = if (refreshRate > 0f) refreshRate else FALLBACK_REFRESH_RATE
        return (NANOS_PER_SECOND / rate).toLong()
    }

    private companion object {
        // used when the display's refresh rate can't be read, or isn't positive
        const val FALLBACK_REFRESH_RATE = 60f
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
