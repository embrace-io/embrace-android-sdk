package io.embrace.android.embracesdk.internal.state

/**
 * Attribute names, event names, limits, and telemetry counter keys for journal-backed app state capture.
 */
object StateV2Constants {
    const val STATE_ATTR_STEM: String = "emb.app.state."
    const val STATE_ATTR_STEM_NO_DOT: String = "emb.app.state"
    const val LEGACY_STATE_ATTR_STEM: String = "emb.state."
    const val LEGACY_STATE_ATTR_STEM_NO_DOT: String = "emb.state"

    const val ATTR_PACKED: String = "emb.app.state.packed"
    const val ATTR_SEQ: String = "emb.app.state.seq"
    const val ATTR_END_SEQ: String = "emb.app.state.end_seq"
    const val ATTR_INITIAL_SEQ: String = "emb.app.state.initial_seq"
    const val ATTR_DROPPED_CHANGES: String = "emb.app.state.dropped_changes"
    const val ATTR_GLOBAL_CHANGE_LIMIT: String = "emb.app.state.global_change_limit"
    const val ATTR_TRUNCATED: String = "emb.app.state.truncated"

    const val ATTR_NAME: String = "emb.app.state.name"
    const val ATTR_NEW_VALUE: String = "emb.app.state.new_value"
    const val ATTR_NEW_VALUE_TYPE: String = "emb.app.state.new_value_type"
    const val ATTR_PREVIOUS_VALUE: String = "emb.app.state.previous_value"
    const val ATTR_PREVIOUS_VALUE_TYPE: String = "emb.app.state.previous_value_type"

    const val PREFIX_VALUE: String = "emb.app.state.value."
    const val PREFIX_VALUE_TYPE: String = "emb.app.state.value_type."
    const val PREFIX_END_VALUE: String = "emb.app.state.end_value."
    const val PREFIX_END_VALUE_TYPE: String = "emb.app.state.end_value_type."
    const val PREFIX_INITIAL_VALUE: String = "emb.app.state.initial_value."
    const val PREFIX_INITIAL_VALUE_TYPE: String = "emb.app.state.initial_value_type."
    const val PREFIX_NOT_IN_SESSION_COUNT: String = "emb.app.state.not_in_session_count."
    const val PREFIX_DROPPED_COUNT: String = "emb.app.state.dropped_count."
    const val PREFIX_CHANGE_LIMIT: String = "emb.app.state.change_limit."
    const val PREFIX_FINAL_VALUE: String = "emb.app.state.final_value."
    const val PREFIX_FINAL_VALUE_TYPE: String = "emb.app.state.final_value_type."
    const val PREFIX_FINAL_SEQ: String = "emb.app.state.final_seq."
    const val PREFIX_STALE: String = "emb.app.state.stale."

    const val ATTR_OBSERVED_TIME_UNIX_NANO: String = "emb.observed_time_unix_nano"
    const val ATTR_ENTITY_TYPE: String = "emb.entity.type"
    const val ATTR_ENTITY_ID: String = "emb.entity.id"
    const val ENTITY_TYPE_PROCESS: String = "process"

    const val VALUE_TYPE_SYSTEM: String = "system"

    const val CHANGE_LOG_SPAN_NAME: String = "emb-states"
    const val CHANGE_LOG_EVENT_PREFIX: String = "emb-state-"
    const val EVENT_NAME_CHANGE: String = "emb.app.state.change"
    const val EVENT_NAME_SNAPSHOT: String = "emb.app.state.snapshot"

    const val MAX_STATE_NAME_LENGTH: Int = 100
    const val MAX_DECLARED_ATTRIBUTE_KEYS: Int = 7
    const val MAX_ATTRIBUTE_KEY_LENGTH: Int = 1000
    const val MAX_VALUE_LENGTH: Int = 2000
    const val GLOBAL_CHANGE_LIMIT: Int = 10_000
    const val SNAPSHOT_WINDOW_SIZE: Int = 64
    const val MAX_WAITING_REPLAY_EVENTS: Int = 1000

    const val LIMIT_STATE_CHANGE: String = "state_change_limit"
    const val LIMIT_GLOBAL_CHANGE: String = "state_global_change_limit"
    const val LIMIT_CHANGE_EVENT: String = "state_change_event"
    const val LIMIT_UNDECLARED_UPDATE: String = "state_undeclared_update"
    const val LIMIT_DECLARATION: String = "state_declaration"
    const val LIMIT_CHANGE_TIME: String = "state_change_time"
    const val LIMIT_JOURNAL_STOPPED: String = "state_journal_stopped"
    const val LIMIT_JOURNAL_UNREAD: String = "state_journal_unread"
    const val LIMIT_REPEAT: String = "state_repeat"
    const val LIMIT_HOSTED_VALUE: String = "state_hosted_value"

    const val RENDERING_ASSOCIATION: String = "association"
    const val RENDERING_VERBOSE: String = "verbose"
}
