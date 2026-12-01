package io.embrace.android.embracesdk.internal.session

/**
 * Enum to discriminate the different ways a session can start / end
 */
enum class LifeEventType(val value: String) {

    /* Session values */
    State("state"),
    Manual("manual"),

    /* Background activity values */
    BkgndState("bkgnd_state"),
    BkgndManual("bkgnd_manual"),
}
