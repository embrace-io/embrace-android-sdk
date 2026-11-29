package io.embrace.android.embracesdk.internal.state

/**
 * Attribute keys, event names and constant values for app state capture. Keys that carry a state's name end with
 * that name.
 */
object AppStateKeys {
    const val STEM: String = "emb.app.state."
    const val STEM_ALONE: String = "emb.app.state"
    const val V1_STEM: String = "emb.state."
    const val V1_STEM_ALONE: String = "emb.state"

    const val PACKED: String = "emb.app.state.packed"
    const val SEQ: String = "emb.app.state.seq"
    const val END_SEQ: String = "emb.app.state.end_seq"
    const val VALUE: String = "emb.app.state.value."
    const val VALUE_TYPE: String = "emb.app.state.value_type."
    const val END_VALUE: String = "emb.app.state.end_value."
    const val END_VALUE_TYPE: String = "emb.app.state.end_value_type."
    const val STALE: String = "emb.app.state.stale."

    const val INITIAL_SEQ: String = "emb.app.state.initial_seq"
    const val INITIAL_VALUE: String = "emb.app.state.initial_value."
    const val INITIAL_VALUE_TYPE: String = "emb.app.state.initial_value_type."
    const val NOT_IN_SESSION_COUNT: String = "emb.app.state.not_in_session_count."
    const val DROPPED_CHANGES: String = "emb.app.state.dropped_changes"
    const val DROPPED_COUNT: String = "emb.app.state.dropped_count."
    const val CHANGE_LIMIT: String = "emb.app.state.change_limit."
    const val GLOBAL_CHANGE_LIMIT: String = "emb.app.state.global_change_limit"
    const val FINAL_VALUE: String = "emb.app.state.final_value."
    const val FINAL_VALUE_TYPE: String = "emb.app.state.final_value_type."
    const val FINAL_SEQ: String = "emb.app.state.final_seq."
    const val TRUNCATED: String = "emb.app.state.truncated"

    const val NAME: String = "emb.app.state.name"
    const val NEW_VALUE: String = "emb.app.state.new_value"
    const val NEW_VALUE_TYPE: String = "emb.app.state.new_value_type"
    const val PREVIOUS_VALUE: String = "emb.app.state.previous_value"
    const val PREVIOUS_VALUE_TYPE: String = "emb.app.state.previous_value_type"

    const val ENTITY_TYPE: String = "emb.entity.type"
    const val ENTITY_ID: String = "emb.entity.id"
    const val ENTITY_PROCESS: String = "process"

    const val OBSERVED_TIME: String = "emb.observed_time_unix_nano"

    const val SYSTEM: String = "system"

    const val CHANGE_EVENT: String = "emb.app.state.change"
    const val SNAPSHOT_EVENT: String = "emb.app.state.snapshot"
    const val CHANGE_LOG_SPAN: String = "emb-states"
    const val CHANGE_LOG_EVENT_PREFIX: String = "emb-state-"

    /**
     * Whether [key] is one an app may not set itself on a log or a span.
     */
    fun isReservedForState(key: String): Boolean = key.startsWith(STEM) || key == STEM_ALONE

    /**
     * Whether [key] may not be declared as an attribute key of a change.
     */
    fun isReservedForChange(key: String): Boolean =
        key.startsWith(STEM) || key == STEM_ALONE || key.startsWith(V1_STEM) || key == V1_STEM_ALONE
}
