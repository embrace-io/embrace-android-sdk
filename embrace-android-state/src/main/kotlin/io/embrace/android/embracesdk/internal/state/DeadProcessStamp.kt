package io.embrace.android.embracesdk.internal.state

/**
 * State recovered from a finished process's journal, for the log that reports that process.
 *
 * @param values each state's last listed value
 * @param seq the highest sequence number the journal holds
 * @param stale the states whose final value the journal cannot vouch for
 */
class DeadProcessStamp(
    val values: List<Pair<String, StateValue>>,
    val seq: Long,
    val stale: Set<String>,
) {
    fun packed(): String = StatePacked.pack(values)
}
