package io.embrace.android.embracesdk.internal.startup

import android.content.Context
import android.util.Log
import androidx.startup.Initializer
import io.embrace.android.embracesdk.Embrace

/**
 * Starts the SDK before `Application.onCreate()`. Apps opt out by removing it from their manifest: see STARTUP.md.
 *
 * Named in this module's manifest, and by apps that remove it, so renaming it is a breaking change.
 */
internal class SdkStartInitializer : Initializer<Unit> {

    override fun create(context: Context) {
        try {
            Embrace.start(context)
        } catch (exc: Throwable) {
            Log.w("Embrace", "Failed to start the Embrace SDK automatically", exc)
        }
    }

    override fun dependencies(): List<Class<out Initializer<*>>> = listOf(ProcessLifecycleInitializer::class.java)
}
