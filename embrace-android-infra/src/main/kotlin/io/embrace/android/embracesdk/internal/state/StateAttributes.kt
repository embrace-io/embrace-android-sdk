package io.embrace.android.embracesdk.internal.state

/**
 * Names of the attributes, events and spans written for app state. They are written by hand here rather than generated,
 * as none of them is registered as a semantic convention yet.
 */
object StateAttributes {
    const val STEM: String = "emb.app.state."
    const val LEGACY_STEM: String = "emb.state."

    const val SEQ: String = "emb.app.state.seq"
    const val END_SEQ: String = "emb.app.state.end_seq"
    const val PACKED: String = "emb.app.state.packed"
    const val STALE_PREFIX: String = "emb.app.state.stale."
    const val OBSERVED_TIME: String = "emb.observed_time_unix_nano"

    const val VALUE_PREFIX: String = "emb.app.state.value."
    const val VALUE_TYPE_PREFIX: String = "emb.app.state.value_type."
    const val END_VALUE_PREFIX: String = "emb.app.state.end_value."
    const val END_VALUE_TYPE_PREFIX: String = "emb.app.state.end_value_type."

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
    const val ENTITY_TYPE: String = "emb.entity.type"
    const val ENTITY_ID: String = "emb.entity.id"

    const val SYSTEM_VALUE_TYPE: String = "system"
    const val PROCESS_ENTITY_TYPE: String = "process"
    const val TRUE: String = "true"

    const val CHANGE_EVENT_NAME: String = "emb.app.state.change"
    const val SNAPSHOT_EVENT_NAME: String = "emb.app.state.snapshot"

    /**
     * Name of the span that lists a session part's changes, before the prefix every SDK span name is given.
     */
    const val CHANGE_LOG_SPAN_NAME: String = "states"
    const val CHANGE_LOG_SPAN_FULL_NAME: String = "emb-states"
    const val CHANGE_LOG_EVENT_PREFIX: String = "emb-state-"

    /**
     * Whether [key] is one only the SDK may write: either stem, with or without its trailing dot.
     */
    fun isReserved(key: String): Boolean =
        key.startsWith(STEM) || key.startsWith(LEGACY_STEM) || key == "emb.app.state" || key == "emb.state"

    /**
     * Whether [key] is under the stem of the current model, which an app may not set on its own telemetry.
     */
    fun isUnderStem(key: String): Boolean = key.startsWith(STEM)
}
