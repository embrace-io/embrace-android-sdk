package io.embrace.android.embracesdk.internal.session.lifecycle

import androidx.lifecycle.ProcessLifecycleOwner
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import java.util.concurrent.Executor

/**
 * Creates the [LifecycleTracker] that detects process state transitions.
 *
 * [ActivityProcessLifecycleTracker] is the default. [AndroidxProcessLifecycleTracker] is only used
 * when the former is disabled by config.
 *
 * @param initialImportance supplies the process importance prefetched when the SDK started.
 * @param importanceExecutor a background executor for re-reading the process importance.
 */
fun createLifecycleTracker(
    configService: ConfigService,
    eventBus: EventBus,
    initialImportance: () -> Int?,
    errorHandler: ErrorHandler,
    importanceExecutor: Executor,
): LifecycleTracker {
    return when {
        configService.config.autoDataCapture.activityProcessLifecycleTrackerEnabled -> {
            ActivityProcessLifecycleTracker(eventBus, initialImportance(), importanceExecutor)
        }
        else -> {
            @Suppress("DEPRECATION")
            AndroidxProcessLifecycleTracker(ProcessLifecycleOwner.get(), errorHandler)
        }
    }
}
