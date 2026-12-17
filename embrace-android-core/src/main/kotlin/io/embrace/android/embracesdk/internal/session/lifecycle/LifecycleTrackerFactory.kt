package io.embrace.android.embracesdk.internal.session.lifecycle

import androidx.lifecycle.ProcessLifecycleOwner
import io.embrace.android.embracesdk.internal.logging.ErrorHandler

fun createLifecycleTracker(errorHandler: ErrorHandler): LifecycleTracker =
    AndroidxProcessLifecycleTracker(ProcessLifecycleOwner.get(), errorHandler)
