package io.embrace.android.embracesdk.internal.state

/**
 * Summarizes the journal of a part left by a process that died, for the telemetry the next launch writes for that part.
 */
class DeadPartState(contents: StateJournalContents) {

    /**
     * The highest sequence number in the journal. Spans that were open when the process died get it as their end sequence
     * number, unless they started at or after it.
     */
    val highestSeq: Long = contents.highestSeq

    /**
     * Each state's most recent journaled value at [highestSeq]: the opening values with every listed change applied.
     */
    val lastListed: StateSnapshot

    /**
     * The states whose [lastListed] value may be out of date: those that hit their own change limit, and all states if
     * the limit shared across states was hit or the journal shows that writing to it stopped early.
     */
    val staleStates: List<String>

    init {
        val values = LinkedHashMap<String, StateValue>()
        val opening = contents.opening.snapshot
        for (i in 0 until opening.size) {
            values[opening.name(i)] = opening.value(i)
        }
        for (change in contents.changes) {
            values[change.name] = change.value
        }
        lastListed = StateSnapshot.of(highestSeq, values.map { it.key to it.value })

        val everyState = contents.stopped || contents.limits.any { it.stateName == null }
        staleStates = if (everyState) {
            values.keys.toList()
        } else {
            contents.limits.mapNotNull { it.stateName }.filter(values::containsKey).distinct()
        }
    }
}
