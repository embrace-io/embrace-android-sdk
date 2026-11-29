package io.embrace.android.embracesdk.internal.state

/**
 * Attribute, span and event names used by app state capture. These are still plain strings rather than generated constants.
 */
object StateNames {
    const val STEM: String = "emb.app.state."

    // attributes stamped on logs
    const val PACKED: String = "emb.app.state.packed"
    const val SEQ: String = "emb.app.state.seq"
    const val VALUE_PREFIX: String = "emb.app.state.value."
    const val VALUE_TYPE_PREFIX: String = "emb.app.state.value_type."
    const val STALE_PREFIX: String = "emb.app.state.stale."
    const val OBSERVED_TIME: String = "emb.observed_time_unix_nano"

    // attributes linking a span to state
    const val END_SEQ: String = "emb.app.state.end_seq"
    const val END_VALUE_PREFIX: String = "emb.app.state.end_value."
    const val END_VALUE_TYPE_PREFIX: String = "emb.app.state.end_value_type."

    // change log span and its attributes
    const val CHANGE_LOG_SPAN_NAME: String = "emb-states"
    const val CHANGE_EVENT_PREFIX: String = "emb-state-"
    const val INITIAL_VALUE_PREFIX: String = "emb.app.state.initial_value."
    const val INITIAL_VALUE_TYPE_PREFIX: String = "emb.app.state.initial_value_type."
    const val INITIAL_SEQ: String = "emb.app.state.initial_seq"
    const val NOT_IN_SESSION_COUNT_PREFIX: String = "emb.app.state.not_in_session_count."
    const val DROPPED_CHANGES: String = "emb.app.state.dropped_changes"
    const val DROPPED_COUNT_PREFIX: String = "emb.app.state.dropped_count."
    const val CHANGE_LIMIT_PREFIX: String = "emb.app.state.change_limit."
    const val GLOBAL_CHANGE_LIMIT: String = "emb.app.state.global_change_limit"
    const val FINAL_VALUE_PREFIX: String = "emb.app.state.final_value."
    const val FINAL_VALUE_TYPE_PREFIX: String = "emb.app.state.final_value_type."
    const val FINAL_SEQ_PREFIX: String = "emb.app.state.final_seq."
    const val TRUNCATED: String = "emb.app.state.truncated"
    const val NEW_VALUE: String = "emb.app.state.new_value"
    const val NEW_VALUE_TYPE: String = "emb.app.state.new_value_type"

    // replayed state events
    const val CHANGE_EVENT_NAME: String = "emb.app.state.change"
    const val SNAPSHOT_EVENT_NAME: String = "emb.app.state.snapshot"
    const val NAME: String = "emb.app.state.name"
    const val PREVIOUS_VALUE: String = "emb.app.state.previous_value"
    const val PREVIOUS_VALUE_TYPE: String = "emb.app.state.previous_value_type"
    const val ENTITY_TYPE: String = "emb.entity.type"
    const val ENTITY_ID: String = "emb.entity.id"
    const val ENTITY_TYPE_PROCESS: String = "process"

    const val SYSTEM: String = "system"
}
