package io.embrace.android.embracesdk.internal.otel.logs

/**
 * A note passed from the SDK's own log call to the SDK's log processor, on the thread that emits a record.
 *
 * Every record the SDK makes carries a time, whether or not whoever asked for the log supplied one, so the record alone does
 * not say which it was. The log call fills the note in just before it emits, the processor, which runs inside that same call,
 * reads it, and the log call clears it afterwards. A record that arrives with no note was not made by the SDK's log call.
 */
object SdkTimedLog {

    /**
     * Index of the element of [slot] that says what the note is: [NO_NOTE], [TIME_FILLED_IN] or [TIME_SUPPLIED].
     */
    const val KIND: Int = 0

    /**
     * Index of the element of [slot] holding the SDK clock reading the log call took, in nanoseconds.
     */
    const val CALLED_AT_NANOS: Int = 1

    /**
     * There is no note: the record being handled was not made by the SDK's log call.
     */
    const val NO_NOTE: Long = 0L

    /**
     * The SDK's log call filled in the record's time itself.
     */
    const val TIME_FILLED_IN: Long = 1L

    /**
     * Whoever asked for the log supplied its time.
     */
    const val TIME_SUPPLIED: Long = 2L

    private val notes = ThreadLocal<LongArray>()

    /**
     * The note of the calling thread. One array serves every record the thread emits.
     */
    fun slot(): LongArray = notes.get() ?: LongArray(2).also(notes::set)
}
