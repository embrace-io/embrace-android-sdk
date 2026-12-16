package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.internal.arch.SessionPartChangeListener
import io.embrace.android.embracesdk.internal.arch.SessionPartEndListener
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.Clock

/**
 * Captures each thread blockage as a live span, with stacktraces sampled while the thread is blocked.
 *
 * A blockage in progress when a session part ends is recorded in that part. If it is still in progress once the next part has
 * started, it is recorded there too, from its original start time with all its samples.
 *
 * Starting and stopping a span runs any span processors the app has added, which could wait on the thread that is ending the
 * session part. Neither is therefore done while holding [lock], which that thread also needs.
 */
internal class ThreadBlockageSampler(
    private val clock: Clock,
    private val destination: TelemetryDestination,
    private val targetThread: Thread,
    private val maxIntervalsPerSession: Int,
    private val maxSamplesPerInterval: Int,
    private val stacktraceFrameLimit: Int,
) : ThreadBlockageListener, SessionPartChangeListener, SessionPartEndListener {

    /**
     * Guards all the state below, as the watchdog thread and the thread ending the session part both use it.
     */
    private val lock = Any()
    private var currentBlockage: ThreadBlockage? = null

    // whether a span should be started for the current blockage. cleared by an attempt, so that one is made per session part
    private var spanPending = false

    // state for the current session part
    private var spanCount = 0
    private var longestDurationsMs: List<Long> = emptyList()

    // true until the next part starts, as a span started in between would be left open across the boundary
    private var partEnded = false

    override fun onThreadBlockageEvent(
        event: ThreadBlockageEvent,
        timestamp: Long,
    ) {
        when (event) {
            ThreadBlockageEvent.Blocked -> onBlocked(timestamp)
            ThreadBlockageEvent.BlockedInterval -> onStillBlocked()
            ThreadBlockageEvent.Unblocked -> onUnblocked(timestamp)
        }
    }

    override fun onPreSessionEnd() {
        val stopSpan = synchronized(lock) {
            currentBlockage?.finishSpan(clock.now()).also {
                spanPending = false
                spanCount = 0
                longestDurationsMs = emptyList()
                partEnded = true
            }
        }
        stopSpan?.invoke()
    }

    /**
     * Leaves the watchdog thread to start a span for a blockage that is still in progress.
     */
    override fun onPostSessionChange() {
        synchronized(lock) {
            partEnded = false
            spanPending = currentBlockage?.span == null
        }
    }

    private fun onBlocked(startTimeMs: Long) {
        synchronized(lock) {
            currentBlockage = ThreadBlockage(
                startTimeMs = startTimeMs,
                stacktraceSampler = ThreadStacktraceSampler(
                    clock = clock,
                    targetThread = targetThread,
                    sampleLimit = maxSamplesPerInterval,
                    stacktraceFrameLimit = stacktraceFrameLimit,
                ),
            )
            spanPending = !partEnded
        }
        startPendingSpan()
    }

    private fun onStillBlocked() {
        val blockage = synchronized(lock) { currentBlockage } ?: return

        // captured outside the lock, as walking the stack is slow and the session part may be ending on another thread. this
        // is safe because only the watchdog thread takes samples
        val sample = blockage.stacktraceSampler.captureSample()

        synchronized(lock) {
            sample?.let(blockage::addSample)
            blockage.span?.onStillBlocked(sample?.sampleTimeMs ?: clock.now())
        }
        startPendingSpan()
    }

    private fun onUnblocked(endTimeMs: Long) {
        startPendingSpan()
        val stopSpan = synchronized(lock) {
            val blockage = currentBlockage ?: return
            currentBlockage = null
            blockage.finishSpan(endTimeMs)?.also { trackDuration(endTimeMs - blockage.startTimeMs) }
        }
        stopSpan?.invoke()
    }

    /**
     * Starts a span for the current blockage if it needs one, unless the session part already has the maximum number of them.
     *
     * Only called on the watchdog thread, so the blockage can't end while its span is starting. The session part can, in which
     * case the span is recorded in the next part.
     */
    private fun startPendingSpan() {
        val blockage = synchronized(lock) {
            if (!spanPending || spanCount >= MAX_SPAN_COUNT) {
                return
            }
            spanPending = false
            currentBlockage ?: return
        }
        val token = destination.startSpanCapture(
            name = "thread-blockage",
            startTimeMs = blockage.startTimeMs,
            type = EmbType.Performance.ThreadBlockage,
        )
        // not the case if there is no active session part, for example
        if (token.isRecording()) {
            synchronized(lock) {
                spanPending = false
                spanCount++
                blockage.span = ThreadBlockageSpan(token, blockage, clock.now(), ::isAmongLongest)
            }
        }
    }

    private fun ThreadBlockage.finishSpan(endTimeMs: Long): (() -> Unit)? = span?.finish(endTimeMs).also { span = null }

    /**
     * If durations are equal, the later blockage ranks higher.
     */
    private fun isAmongLongest(durationMs: Long): Boolean =
        longestDurationsMs.count { it > durationMs } < maxIntervalsPerSession

    private fun trackDuration(durationMs: Long) {
        val durations = (longestDurationsMs + durationMs).sortedDescending()
        longestDurationsMs = if (durations.size > maxIntervalsPerSession) durations.dropLast(1) else durations
    }

    private companion object {
        private const val MAX_SPAN_COUNT = 100
    }
}
