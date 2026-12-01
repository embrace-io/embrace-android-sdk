package io.embrace.android.embracesdk.internal.state

/**
 * Attribute keys and names state capture writes.
 */
object StateKeys {
    const val PREFIX: String = "emb.app.state."
    const val LEGACY_PREFIX: String = "emb.state."

    const val PACKED: String = "emb.app.state.packed"
    const val SEQUENCE: String = "emb.app.state.seq"
    const val END_SEQUENCE: String = "emb.app.state.end_seq"
    const val VALUE_PREFIX: String = "emb.app.state.value."
    const val VALUE_TYPE_PREFIX: String = "emb.app.state.value_type."
    const val END_VALUE_PREFIX: String = "emb.app.state.end_value."
    const val END_VALUE_TYPE_PREFIX: String = "emb.app.state.end_value_type."
    const val STALE_PREFIX: String = "emb.app.state.stale."

    const val INITIAL_SEQUENCE: String = "emb.app.state.initial_seq"
    const val INITIAL_VALUE_PREFIX: String = "emb.app.state.initial_value."
    const val INITIAL_VALUE_TYPE_PREFIX: String = "emb.app.state.initial_value_type."
    const val NOT_IN_SESSION_COUNT_PREFIX: String = "emb.app.state.not_in_session_count."
    const val DROPPED_CHANGES: String = "emb.app.state.dropped_changes"
    const val DROPPED_COUNT_PREFIX: String = "emb.app.state.dropped_count."
    const val CHANGE_LIMIT_PREFIX: String = "emb.app.state.change_limit."
    const val GLOBAL_CHANGE_LIMIT: String = "emb.app.state.global_change_limit"
    const val FINAL_VALUE_PREFIX: String = "emb.app.state.final_value."
    const val FINAL_VALUE_TYPE_PREFIX: String = "emb.app.state.final_value_type."
    const val FINAL_SEQUENCE_PREFIX: String = "emb.app.state.final_seq."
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
}
