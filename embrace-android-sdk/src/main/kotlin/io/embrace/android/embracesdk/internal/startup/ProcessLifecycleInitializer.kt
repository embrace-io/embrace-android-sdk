package io.embrace.android.embracesdk.internal.startup

import android.app.Application
import android.content.Context
import androidx.startup.Initializer
import io.embrace.android.embracesdk.internal.session.lifecycle.ActivityProcessLifecycleTracker

/**
 * Observes activities from before the first is created, so that the process state is right however late the SDK starts.
 */
internal class ProcessLifecycleInitializer : Initializer<Unit> {

    override fun create(context: Context) {
        ActivityProcessLifecycleTracker.attach(context.applicationContext as Application)
    }

    override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()
}
