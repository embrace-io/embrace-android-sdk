package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.internal.state.StateStamp
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey

/**
 * Marks a log record as SDK-originated and carries per-record facts that are not part of the record. It lives in the
 * emit context under a private key, so app code cannot forge it: records without it came through the public
 * OpenTelemetry API, regardless of their attributes or instrumentation scope.
 *
 * [givenTime] is whether the caller of the SDK's log call gave the log a time, as against the SDK timing it now.
 * [otherProcess] is whether the log describes a process other than the one writing it, in which case nothing of this
 * process's state belongs on it, and [otherProcessState] is what that other process recorded of its own, if known.
 * [appReceiversOnly] marks a record made for the app's own processors and exporters and never for Embrace.
 */
class SdkLogMark private constructor(
    val givenTime: Boolean,
    val otherProcess: Boolean,
    val otherProcessState: StateStamp?,
    val appReceiversOnly: Boolean,
) {
    /**
     * [context] with this mark in it, for the logger to be handed.
     */
    fun on(context: Context): Context = context.set(KEY, this)

    companion object {
        private val KEY: ContextKey<SdkLogMark> = createContextKey("embrace-sdk-log")

        // shared, since nearly every log is one of these two
        private val UNTIMED =
            SdkLogMark(givenTime = false, otherProcess = false, otherProcessState = null, appReceiversOnly = false)
        private val TIMED =
            SdkLogMark(givenTime = true, otherProcess = false, otherProcessState = null, appReceiversOnly = false)
        private val APP_RECEIVERS_ONLY =
            SdkLogMark(givenTime = true, otherProcess = false, otherProcessState = null, appReceiversOnly = true)

        /** The mark of a log about this process. */
        fun ofThisProcess(givenTime: Boolean): SdkLogMark = if (givenTime) TIMED else UNTIMED

        /** Mark for a log describing a terminated process, with that process's last recorded state. */
        fun ofOtherProcess(givenTime: Boolean, state: StateStamp?): SdkLogMark =
            SdkLogMark(givenTime = givenTime, otherProcess = true, otherProcessState = state, appReceiversOnly = false)

        /** The mark of a record that goes to the app's own processors and exporters alone. */
        fun forAppReceiversOnly(): SdkLogMark = APP_RECEIVERS_ONLY

        fun from(context: Context): SdkLogMark? = context.get(KEY)
    }
}
