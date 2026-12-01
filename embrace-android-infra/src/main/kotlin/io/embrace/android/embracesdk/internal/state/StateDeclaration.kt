package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.utils.event.EventKey

/**
 * Receives a value for a state that came from a layer hosted on top of the SDK instead of from the state's own instrumentation.
 */
fun interface HostedStateReportHandler {

    /**
     * Called with the reported [value] and the time it took effect, in milliseconds by the SDK's clock.
     */
    fun onHostedReport(value: String, timestampMs: Long)
}

/**
 * Registration of one state with [StateRecorder]. Updates are matched to it by reference, so a data source must reuse the
 * instance it registered.
 *
 * @param name the state's name
 * @param changeLimit how many changes of the state one session part may list
 * @param attributeKeys the keys a change of the state may carry attributes under
 * @param hostedReports where a value reported by a hosted layer is sent, or null if the state takes none
 */
class StateDeclaration(
    val name: String,
    val changeLimit: Int,
    val attributeKeys: List<String> = emptyList(),
    val hostedReports: HostedStateReportHandler? = null,
)

/**
 * One report of a state's value, as its data source emits it.
 *
 * @param declaration the declaration of the data source making the report
 * @param value the reported value
 * @param timestampMs when the value took effect, by the SDK's clock
 * @param attributes attributes for this update's change record, filtered by the declared keys
 * @param droppedCount number of transitions the caller skipped since its previous update; 0 if none or unknown
 */
class StateUpdate(
    val declaration: StateDeclaration,
    val value: StateValue,
    val timestampMs: Long,
    val attributes: Map<String, String> = emptyMap(),
    val droppedCount: Int = 0,
)

/**
 * The event bus channels state data sources publish on.
 */
object StateChannels {

    /**
     * Carries each data source's declaration of its state.
     */
    @JvmField
    val DECLARATION: EventKey<StateDeclaration> = EventKey()

    /**
     * Carries each update of a declared state.
     */
    @JvmField
    val UPDATE: EventKey<StateUpdate> = EventKey()
}

/**
 * Names the SDK's own telemetry counts state capture makes.
 */
object StateCounts {
    const val STATE_LIMIT: String = "state_change_limit"
    const val GLOBAL_LIMIT: String = "state_global_change_limit"
    const val EVENT_LEFT_OUT: String = "state_change_event"
    const val UNDECLARED_UPDATE: String = "state_undeclared_update"
    const val DECLARATION_REFUSED: String = "state_declaration"
    const val TIME_REFUSED: String = "state_change_time"
    const val JOURNAL_STOPPED: String = "state_journal_stopped"
    const val JOURNAL_UNREAD: String = "state_journal_unread"
    const val REPEAT: String = "state_repeat"
    const val HOSTED_VALUE: String = "state_hosted_value"
}

/**
 * Attribute keys and names state capture writes.
 */
object StateKeys {
    const val STEM: String = "emb.app.state."
    const val LEGACY_STEM: String = "emb.state."

    const val PACKED: String = "emb.app.state.packed"
    const val SEQ: String = "emb.app.state.seq"
    const val END_SEQ: String = "emb.app.state.end_seq"
    const val VALUE_PREFIX: String = "emb.app.state.value."
    const val VALUE_TYPE_PREFIX: String = "emb.app.state.value_type."
    const val END_VALUE_PREFIX: String = "emb.app.state.end_value."
    const val END_VALUE_TYPE_PREFIX: String = "emb.app.state.end_value_type."
    const val STALE_PREFIX: String = "emb.app.state.stale."

    const val INITIAL_SEQ: String = "emb.app.state.initial_seq"
    const val INITIAL_VALUE_PREFIX: String = "emb.app.state.initial_value."
    const val INITIAL_VALUE_TYPE_PREFIX: String = "emb.app.state.initial_value_type."
    const val NOT_IN_SESSION_COUNT_PREFIX: String = "emb.app.state.not_in_session_count."
    const val DROPPED_CHANGES: String = "emb.app.state.dropped_changes"
    const val DROPPED_COUNT_PREFIX: String = "emb.app.state.dropped_count."
    const val CHANGE_LIMIT_PREFIX: String = "emb.app.state.change_limit."
    const val GLOBAL_CHANGE_LIMIT: String = "emb.app.state.global_change_limit"
    const val FINAL_VALUE_PREFIX: String = "emb.app.state.final_value."
    const val FINAL_VALUE_TYPE_PREFIX: String = "emb.app.state.final_value_type."
    const val FINAL_SEQ_PREFIX: String = "emb.app.state.final_seq."
    const val TRUNCATED: String = "emb.app.state.truncated"

    const val NAME: String = "emb.app.state.name"
    const val NEW_VALUE: String = "emb.app.state.new_value"
    const val NEW_VALUE_TYPE: String = "emb.app.state.new_value_type"
    const val PREVIOUS_VALUE: String = "emb.app.state.previous_value"
    const val PREVIOUS_VALUE_TYPE: String = "emb.app.state.previous_value_type"

    const val SYSTEM_VALUE_TYPE: String = "system"
    const val OBSERVED_TIME: String = "emb.observed_time_unix_nano"

    const val CHANGE_LOG_SPAN_NAME: String = "emb-states"
    const val CHANGE_EVENT_NAME_PREFIX: String = "emb-state-"
    const val CHANGE_EVENT: String = "emb.app.state.change"
    const val SNAPSHOT_EVENT: String = "emb.app.state.snapshot"
    const val ENTITY_TYPE: String = "emb.entity.type"
    const val ENTITY_ID: String = "emb.entity.id"
    const val ENTITY_TYPE_PROCESS: String = "process"

    /**
     * Whether [key] is one only the SDK may write on a log or a span.
     */
    fun isReserved(key: String): Boolean = key.startsWith(STEM)

    /**
     * Whether [key] may not be declared as the key of a change attribute.
     */
    fun isRefusedAttributeKey(key: String): Boolean =
        key.startsWith(STEM) || key.startsWith(LEGACY_STEM) || key == "emb.app.state" || key == "emb.state"
}
