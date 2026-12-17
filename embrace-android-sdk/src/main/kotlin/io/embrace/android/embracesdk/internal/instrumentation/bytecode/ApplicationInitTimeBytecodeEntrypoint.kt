package io.embrace.android.embracesdk.internal.instrumentation.bytecode

import android.app.Application
import androidx.annotation.Keep
import io.embrace.android.embracesdk.Embrace
import io.embrace.android.embracesdk.annotation.InternalApi
import io.embrace.android.embracesdk.internal.session.lifecycle.ProcessLifecycle

/**
 * @hide
 */
@InternalApi
@Keep
public object ApplicationInitTimeBytecodeEntrypoint {

    /**
     * Also observes the process lifecycle, for apps that disable androidx.startup and so don't run its initializer.
     */
    @Keep
    @JvmStatic
    public fun applicationInitStart(application: Application) {
        ProcessLifecycle.attach(application)
        applicationInitStart()
    }

    @Keep
    @JvmStatic
    public fun applicationInitStart() {
        Embrace.applicationInitStart()
    }

    @Keep
    @JvmStatic
    public fun applicationInitEnd() {
        Embrace.applicationInitEnd()
    }
}
