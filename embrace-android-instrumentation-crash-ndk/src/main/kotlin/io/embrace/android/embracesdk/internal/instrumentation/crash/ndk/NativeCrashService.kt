package io.embrace.android.embracesdk.internal.instrumentation.crash.ndk

import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.state.snapshot.DeadProcessStamp

/**
 * Service to retrieve and delivery native crash data
 */
interface NativeCrashService {

    /**
     * Return a summary of every native crash that has been recorded by the SDK
     */
    fun getNativeCrashes(): List<NativeCrashData>

    /**
     * Send the given native crash, reading its report from disk at send time. A crash that has been deleted
     * has already been handled and is not sent again; one whose report can't be read is sent without it.
     *
     * [stateStamp] is what the process that crashed left of its state, or null if it left nothing that is known.
     * The crash is never sent with the state of the process that sends it.
     */
    fun sendNativeCrash(
        nativeCrash: NativeCrashData,
        userSessionProperties: Map<String, String>,
        metadata: Map<String, String>,
        stateStamp: DeadProcessStamp?,
    )

    /**
     * Delete the data files associated with all the native crashes that have been recorded by the SDK
     */
    fun deleteAllNativeCrashes()

    /**
     * Delete the data files associated with the given [nativeCrash].
     */
    fun deleteNativeCrash(nativeCrash: NativeCrashData)
}
