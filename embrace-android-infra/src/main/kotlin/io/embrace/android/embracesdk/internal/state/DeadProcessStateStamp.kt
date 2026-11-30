package io.embrace.android.embracesdk.internal.state

import java.util.concurrent.ConcurrentHashMap

/**
 * State attributes for a log describing an earlier, terminated process: per state the final value found in that process's
 * journal, the journal's highest sequence number, and which states may have changed again without it being listed.
 */
class DeadProcessStateStamp(
    val names: List<String>,
    val values: List<StateValue>,
    val sequence: Long,
    val staleNames: Set<String>,
) {
    val packed: String by lazy(LazyThreadSafetyMode.PUBLICATION) { packStateValues(names.size, names::get, values::get) }
}

/**
 * Holds the stamp of a dead process's session part from the moment the part is delivered until the log about that process has
 * been written. A stamp is only ever handed to a log that names the same session part, so no other log can pick it up.
 */
class DeadProcessStateStamps {

    private val stamps = ConcurrentHashMap<String, DeadProcessStateStamp>()

    fun put(sessionPartId: String, stamp: DeadProcessStateStamp) {
        stamps[sessionPartId] = stamp
    }

    fun take(sessionPartId: String): DeadProcessStateStamp? = stamps.remove(sessionPartId)

    fun remove(sessionPartId: String) {
        stamps.remove(sessionPartId)
    }
}
