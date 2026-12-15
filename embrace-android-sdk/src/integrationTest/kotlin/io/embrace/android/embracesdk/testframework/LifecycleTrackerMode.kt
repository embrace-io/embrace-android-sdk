package io.embrace.android.embracesdk.testframework

/**
 * The process lifecycle tracker an integration test runs against.
 */
internal enum class LifecycleTrackerMode {

    /**
     * ActivityProcessLifecycleTracker, driven by real activity callbacks.
     */
    ACTIVITY,

    /**
     * AndroidxProcessLifecycleTracker, driven by a fake lifecycle owner.
     */
    ANDROIDX,
}
