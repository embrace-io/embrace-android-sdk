package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.internal.state.StateStamp

/**
 * The process a log describes. The caller states it explicitly because record attributes such as the telemetry type
 * can be set by apps and are therefore not a reliable signal.
 */
sealed class LogProcess {

    /**
     * The process that writes the log.
     */
    object Current : LogProcess()

    /**
     * A previous, terminated process. The current process's state must not be attached to such a log. [state] is the
     * terminated process's last recorded state, when available.
     */
    class Dead(val state: StateStamp?) : LogProcess()
}
