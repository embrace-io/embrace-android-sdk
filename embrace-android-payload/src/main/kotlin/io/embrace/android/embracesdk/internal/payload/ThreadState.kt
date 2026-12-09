package io.embrace.android.embracesdk.internal.payload

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Suppress("unused")
@Serializable
enum class ThreadState(val code: Int) {
    @SerialName("NEW")
    New(0),

    @SerialName("RUNNABLE")
    Runnable(1),

    @SerialName("BLOCKED")
    Blocked(2),

    @SerialName("WAITING")
    Waiting(3),

    @SerialName("TIMED_WAITING")
    TimedWaiting(4),

    @SerialName("TERMINATED")
    Terminated(5),
}
