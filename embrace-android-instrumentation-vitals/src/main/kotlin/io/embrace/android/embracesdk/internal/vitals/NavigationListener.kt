package io.embrace.android.embracesdk.internal.vitals

import androidx.annotation.MainThread

/**
 * Receives the navigation signals that mark a screen load: navigation start and end from [ActivityNavigationSource], and window
 * focus from [VitalsWindowCallback], on the main thread. Every signal defaults to doing nothing.
 */
internal interface NavigationListener {

    /**
     * A navigation began towards [screenName] (if known) — confirms a possible screen load. The [eventTime] is the
     * [android.os.SystemClock.uptimeMillis] that the event occurred.
     */
    @MainThread
    fun onNavigationStart(screenName: String?, eventTime: Long) {}

    /**
     * A navigation reached [screenName] (if known) — arms the settle that ends the screen load. The [eventTime] is the
     * [android.os.SystemClock.uptimeMillis] that the event occurred.
     */
    @MainThread
    fun onNavigationEnd(screenName: String?, eventTime: Long) {}

    /**
     * The window gained input focus: the open transition finished, extending an in-flight screen load past
     * the animation tail.
     */
    @MainThread
    fun onWindowFocused() {}
}
