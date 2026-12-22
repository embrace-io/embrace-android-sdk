package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.arch.schema.AppTerminationCause
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSdkSpan
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.spans.CurrentSessionPartSpan
import io.embrace.android.embracesdk.spans.ErrorCode
import java.util.concurrent.atomic.AtomicInteger

class FakeCurrentSessionPartSpan(
    private val clock: FakeClock = FakeClock(),
) : CurrentSessionPartSpan {
    val addedEvents = mutableListOf<SpanEventData>()
    val attributes = mutableMapOf<String, String>()
    val stoppedSpans = mutableSetOf<String>()
    var initializedCallCount: Int = 0
    var discardCount: Int = 0
    var spanLinksPaused: Boolean = false
    var pauseSpanLinksCount: Int = 0
    var sessionPartSpan: FakeEmbraceSdkSpan? = null

    /** Invoked with the stopped session span whenever [endSession] ends one, as the OTel export does. */
    var onSessionSpanCompleted: (List<Span>) -> Unit = {}

    /**
     * Records the [canAddEvent] arg for each call, so tests can assert how an event was classified.
     */
    val canAddEventCalls = mutableListOf<Boolean>()
    var canAddEventResult: Boolean = true

    private val sessionIteration = AtomicInteger(1)

    override fun initializeService(sdkInitStartTimeMs: Long) {
        sessionPartSpan = newSessionPartSpan(sdkInitStartTimeMs)
    }

    override fun current(): EmbraceSdkSpan? {
        return sessionPartSpan
    }

    override fun initialized(): Boolean {
        initializedCallCount++
        return true
    }

    override fun readySession(): Boolean {
        sessionPartSpan = newSessionPartSpan(clock.now())
        return true
    }

    override fun endSession(
        startNewSession: Boolean,
        appTerminationCause: AppTerminationCause?,
    ): List<Span> {
        val endingSessionPartSpan = checkNotNull(sessionPartSpan)
        val errorCode = if (appTerminationCause != null) {
            ErrorCode.Failure
        } else {
            null
        }
        endingSessionPartSpan.end(errorCode, clock.now())
        val payload = listOf(checkNotNull(endingSessionPartSpan.snapshot()))
        onSessionSpanCompleted(payload)
        sessionIteration.incrementAndGet()
        sessionPartSpan = if (appTerminationCause == null) newSessionPartSpan(clock.now()) else null
        return payload
    }

    override fun discardSession() {
        discardCount++
        sessionPartSpan = null
    }

    override fun canStartNewSpan(internal: Boolean, type: EmbType): Boolean {
        return true
    }

    override fun canAddEvent(isBreadcrumb: Boolean): Boolean {
        canAddEventCalls.add(isBreadcrumb)
        return canAddEventResult
    }

    override fun getId(): String {
        return "testSessionId$sessionIteration"
    }

    override fun spanStopCallback(spanId: String) {
        stoppedSpans.add(spanId)
    }

    override fun pauseSpanLinks() {
        pauseSpanLinksCount++
        spanLinksPaused = true
    }

    override fun resumeSpanLinks() {
        spanLinksPaused = false
    }

    private fun newSessionPartSpan(startTimeMs: Long) =
        FakeEmbraceSdkSpan.sessionPartSpan(
            userSessionId = "fake-session-span-id",
            startTimeMs = startTimeMs
        )
}
