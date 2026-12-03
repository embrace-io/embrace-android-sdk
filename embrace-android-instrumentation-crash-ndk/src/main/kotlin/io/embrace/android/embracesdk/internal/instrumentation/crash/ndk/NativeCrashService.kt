package io.embrace.android.embracesdk.internal.instrumentation.crash.ndk

import io.embrace.android.embracesdk.internal.payload.NativeCrashData
import io.embrace.android.embracesdk.internal.state.StateStamp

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
     * [state] is the crashed process's last recorded state, if any. It is passed by argument rather than stored, which
     * scopes it to this one log.
     */
    fun sendNativeCrash(
        nativeCrash: NativeCrashData,
        userSessionProperties: Map<String, String>,
        metadata: Map<String, String>,
        state: StateStamp?,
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
