package io.embrace.android.embracesdk.internal.state

/**
 * The state a log about a process that died is stamped with, read from that process's journal.
 *
 * @param values each state's last listed value
 * @param seq the highest sequence number the journal holds
 * @param stale the states whose last listed value may not have been their last
 */
class DeadProcessStamp(
    val values: List<Pair<String, StateValue>>,
    val seq: Long,
    val stale: Set<String>,
) {
    fun packed(): String = StatePacked.pack(values)
}
