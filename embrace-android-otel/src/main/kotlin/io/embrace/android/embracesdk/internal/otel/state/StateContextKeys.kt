package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.StateLogStamp
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey

/**
 * Context keys the SDK sets when it emits a log or starts a span. Processors read these rather than attributes, which an app
 * can write freely.
 */
object StateContextKeys {

    /**
     * Set on records meant for app processors and exporters only. Embrace's processor does not store them.
     */
    val APP_ONLY_RECORD: ContextKey<Boolean> = createContextKey("embrace-app-only-record")

    /**
     * Set on every log the SDK's own log call emits, with whether that call was given a time. A record without it is one an app
     * made, whatever its logger's scope.
     */
    val SDK_LOG: ContextKey<Boolean> = createContextKey("embrace-sdk-log-given-time")

    /**
     * The state stamp of a log that describes another process, in place of the one that holds now.
     */
    val LOG_STAMP: ContextKey<StateLogStamp> = createContextKey("embrace-log-state-stamp")

    /**
     * What a span read of the state as it started, for the processors that see it start.
     */
    val SPAN_STATE: ContextKey<StateSpanValues> = createContextKey("embrace-span-state")

    /**
     * The stamp of a log that describes another process whose values are unknown, which carries no state.
     */
    val NO_STAMP: StateLogStamp = StateLogStamp(StateSnapshot.EMPTY, emptySet())
}
