package io.embrace.android.embracesdk.internal.otel.logs

/**
 * A note passed between the SDK's own log call and the SDK's log processor, on the thread that emits a record.
 *
 * Every record the SDK makes carries a time, whether or not whoever asked for the log supplied one, so the record alone does
 * not say which it was. The log call leaves the note just before it emits a record whose time it filled in itself, and the
 * processor, which runs inside that same call, picks it up. A record that arrives with no note and with a time set got that
 * time from its caller.
 */
object SdkTimedLog {

    private val noted = ThreadLocal<BooleanArray>()

    /**
     * Says that the next record emitted on this thread has a time the SDK filled in.
     */
    fun announce() {
        note()[0] = true
    }

    /**
     * Returns whether a note was left for the record now being handled on this thread, and clears it, so that it can never be
     * taken for the note of a later record.
     */
    fun take(): Boolean {
        val note = note()
        val left = note[0]
        note[0] = false
        return left
    }

    private fun note(): BooleanArray = noted.get() ?: BooleanArray(1).also(noted::set)
}
