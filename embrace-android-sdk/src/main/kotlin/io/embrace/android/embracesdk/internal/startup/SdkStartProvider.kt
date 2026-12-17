package io.embrace.android.embracesdk.internal.startup

import io.embrace.android.embracesdk.Embrace
import io.embrace.android.embracesdk.internal.config.instrumented.InstrumentedConfigImpl

/**
 * Starts the SDK before `Application.onCreate()`. Apps opt out by naming it in their manifest, so don't rename it.
 */
internal class SdkStartProvider : ProcessLifecycleProvider() {

    override fun onCreate(): Boolean {
        super.onCreate()
        // without an app ID a start fails unless the app has added an OTel exporter, and only one start is attempted
        if (!InstrumentedConfigImpl.project.getAppId().isNullOrEmpty()) {
            context?.let { Embrace.start(it) }
        }
        return true
    }
}
