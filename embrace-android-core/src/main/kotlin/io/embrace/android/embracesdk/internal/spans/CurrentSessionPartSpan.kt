package io.embrace.android.embracesdk.internal.spans

import io.embrace.android.embracesdk.internal.Initializable
import io.embrace.android.embracesdk.internal.arch.schema.AppTerminationCause
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.payload.Span

/**
 * Abstraction of the current session part span
 */
interface CurrentSessionPartSpan : Initializable {
    /**
     * Ensure there exists a session part span that is ready to take in data, and create one if it's possible.
     * Returns true if an active session part span exists at the time the method returns.
     */
    fun readySession(): Boolean

    /**
     * End the current session part span and start a new one if the app is not terminating
     */
    fun endSession(
        startNewSession: Boolean,
        appTerminationCause: AppTerminationCause? = null,
    ): List<Span>

    /**
     * Drop the current session part span without ending or delivering it, with the events and attributes recorded on it. Spans
     * already completed are kept for the next session part. The next session part span is created by [readySession] and is not
     * linked to the dropped one.
     */
    fun discardSession()

    /**
     * Returns true if a span with the given parameters can be started in the current session
     */
    fun canStartNewSpan(internal: Boolean, type: EmbType): Boolean

    /**
     * Returns true if a span event can be added to the current session part span. Breadcrumbs are counted against a
     * separate, remotely configurable limit. Once this method returns true, the event is assumed to have been added and
     * will be counted towards the limits, so make sure there's no case afterwards where an event is not added.
     */
    fun canAddEvent(isBreadcrumb: Boolean): Boolean

    /**
     * Returns the current session part ID
     */
    fun getId(): String

    /**
     * Callback to be invoked when a span is just about to be stopped. A span recorded with the session IDs of when it ended, and
     * no session part then, is not linked to a session part.
     */
    fun spanStopCallback(spanId: String)

    /**
     * Stops linking spans that end to the session part span, while no session part has started on it.
     */
    fun pauseSpanLinks()

    /**
     * Links spans that end to the session part span again, once a session part has started on it.
     */
    fun resumeSpanLinks()

    /**
     * Returns the current session part span, if any.
     */
    fun current(): EmbraceSdkSpan?
}
