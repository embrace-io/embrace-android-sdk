package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.internal.utils.event.EventKey
import io.embrace.android.embracesdk.internal.utils.event.StateKey

/**
 * Registration data a state's data source supplies when capture starts: [name], a cap on changes listed per part,
 * permitted change attribute keys, and an optional receiver for hosted SDK reports.
 */
class StateDeclaration(
    val name: String,
    val changeLimit: Int,
    val attributeKeys: List<String>,
    val hostedReports: HostedStateReceiver?,
) {
    companion object {
        /**
         * The event bus channel declarations travel on.
         */
        val KEY: EventKey<StateDeclaration> = EventKey()
    }
}

/**
 * Takes a value a hosted SDK reports for a state, to be judged by the state's own data source.
 */
fun interface HostedStateReceiver {
    fun onHostedReport(value: String, timeMs: Long)
}

/**
 * A reported value of a state. [value] is already truncated to the maximum length, [timeMs] is the reporter's timestamp
 * for when the value applied, and [droppedChanges] is the number of changes the instrumentation missed since its last
 * update.
 */
class StateUpdate(
    val declaration: StateDeclaration,
    val value: String,
    val generated: Boolean,
    val timeMs: Long,
    val attributes: Map<String, String>,
    val droppedChanges: Int,
) {
    companion object {
        /**
         * The event bus channel updates travel on.
         */
        val KEY: EventKey<StateUpdate> = EventKey()
    }
}

/**
 * Present on the event bus when state is recorded by the recorder rather than as a span for each state. A data source
 * reads it once, as its capture starts.
 */
class StateRecordingMode(
    /**
     * The earliest time a report may carry, on the SDK's clock: when the process started.
     */
    val processStartMs: Long,
) {
    companion object {
        val KEY: StateKey<StateRecordingMode> = StateKey()
    }
}
