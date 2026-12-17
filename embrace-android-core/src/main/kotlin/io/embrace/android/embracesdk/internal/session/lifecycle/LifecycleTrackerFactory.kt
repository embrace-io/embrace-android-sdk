package io.embrace.android.embracesdk.internal.session.lifecycle

import androidx.lifecycle.ProcessLifecycleOwner
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.logging.ErrorHandler

/**
 * Creates the [LifecycleTracker] that detects process state transitions.
 *
 * [ActivityProcessLifecycleTracker] is the default. [AndroidxProcessLifecycleTracker] is only used
 * when the former is disabled by config.
 */
fun createLifecycleTracker(
    configService: ConfigService,
    errorHandler: ErrorHandler,
    processLifecycleMonitor: () -> ProcessLifecycleMonitor,
): LifecycleTracker {
    return when {
        configService.config.autoDataCapture.activityProcessLifecycleTrackerEnabled -> {
            ActivityProcessLifecycleTracker(processLifecycleMonitor())
        }
        else -> {
            @Suppress("DEPRECATION")
            AndroidxProcessLifecycleTracker(ProcessLifecycleOwner.get(), errorHandler)
        }
    }
}
