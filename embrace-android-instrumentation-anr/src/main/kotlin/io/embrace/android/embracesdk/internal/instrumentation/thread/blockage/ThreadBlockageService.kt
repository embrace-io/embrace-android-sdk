package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.internal.arch.CrashTeardownHandler
import io.embrace.android.embracesdk.internal.arch.SessionPartChangeListener
import io.embrace.android.embracesdk.internal.arch.SessionPartEndListener
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateListener

/**
 * Service which detects when the application is not responding.
 */
interface ThreadBlockageService :
    SessionPartChangeListener,
    SessionPartEndListener,
    CrashTeardownHandler,
    ProcessStateListener,
    AutoCloseable {

    /**
     * Initializes capture of ANRs
     */
    fun startCapture()

    /**
     * Test hook not intended for production use. This simulates the target thread responding to messages
     * again (and therefore ending an ANR).
     */
    fun simulateTargetThreadResponse()
}
