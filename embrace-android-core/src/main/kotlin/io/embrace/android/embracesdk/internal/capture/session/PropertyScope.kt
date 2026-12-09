package io.embrace.android.embracesdk.internal.capture.session

/**
 * Defines the lifetime/persistence scope of a user session property.
 */
enum class PropertyScope {

    /**
     * Cleared when the current user session ends.
     */
    UserSession,

    /**
     * Cleared when the process terminates.
     */
    Process,

    /**
     * Survives process death and is applied to all future sessions until explicitly removed.
     */
    Permanent,
}
