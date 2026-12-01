package io.embrace.android.embracesdk.internal.state

/**
 * Where the recorder and its helpers count what they refuse, leave out or cut short. Each call counts one occurrence of [kind].
 */
fun interface StateCounter {
    fun count(kind: String)

    companion object {
        const val CHANGE_LIMIT: String = "state_change_limit"
        const val GLOBAL_CHANGE_LIMIT: String = "state_global_change_limit"
        const val CHANGE_EVENT: String = "state_change_event"
        const val UNDECLARED_UPDATE: String = "state_undeclared_update"
        const val DECLARATION: String = "state_declaration"
        const val CHANGE_TIME: String = "state_change_time"
        const val JOURNAL_STOPPED: String = "state_journal_stopped"
        const val JOURNAL_UNREAD: String = "state_journal_unread"
        const val REPEAT: String = "state_repeat"
        const val HOSTED_VALUE: String = "state_hosted_value"

        val ALL: List<String> = listOf(
            CHANGE_LIMIT,
            GLOBAL_CHANGE_LIMIT,
            CHANGE_EVENT,
            UNDECLARED_UPDATE,
            DECLARATION,
            CHANGE_TIME,
            JOURNAL_STOPPED,
            JOURNAL_UNREAD,
            REPEAT,
            HOSTED_VALUE,
        )
    }
}
