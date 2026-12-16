package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.internal.arch.datasource.SpanToken
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.semconv.EmbAnrAttributes

/**
 * Records a [ThreadBlockage] on a live span in one session part. Samples are withheld from the span, and kept only in
 * memory, until the blockage is long enough for [keepsSamples] to accept its duration.
 *
 * **Do not copy this pattern for other telemetry.** Anything withheld is lost if the process dies. It is acceptable
 * here only because:
 *
 * - only the longest blockages in a session part keep their samples, so withheld samples would be removed before
 *   delivery anyway
 * - only one blockage is in progress at a time and it only gets longer, so once it qualifies it can't stop qualifying before
 *   it ends
 * - stacktraces are large enough that recording all of them has a real memory and disk cost
 *
 * This class is not thread-safe, so callers must serialize access to it.
 */
internal class ThreadBlockageSpan(
    private val token: SpanToken,
    private val blockage: ThreadBlockage,
    currentTimeMs: Long,
    private val keepsSamples: (durationMs: Long) -> Boolean,
) {

    private var recordedSampleCount = 0
    private var qualified = false

    init {
        setIntervalCode(ThreadBlockageIntervalCode.SAMPLES_CLEARED)
        onStillBlocked(currentTimeMs)
    }

    /**
     * Records that the thread was still blocked at [timeMs], and any new samples if the blockage qualifies.
     *
     * If the process dies, the span ends when it was last persisted. Multi-file persistence only writes a span that has
     * changed, so updating the last known time is what keeps that end time close to the real one.
     */
    fun onStillBlocked(timeMs: Long) {
        token.setSystemAttribute(EmbAnrAttributes.LAST_KNOWN_TIME_UNIX_NANO, timeMs.millisToNanos().toString())

        // never re-evaluated after qualifying, as the end time can be earlier than the last sample: it is read on the blocked
        // thread when it responds, by when the watchdog thread may have taken another sample
        if (!qualified) {
            qualified = keepsSamples(timeMs - blockage.startTimeMs)
            if (!qualified) {
                return
            }
            setIntervalCode(ThreadBlockageIntervalCode.DEFAULT)
        }
        while (recordedSampleCount < blockage.samples.size) {
            val sample = blockage.samples[recordedSampleCount++]
            token.addSystemEvent(sample.name, sample.timestampNanos.nanosToMillis(), sample.attributes)
        }
    }

    /**
     * Records the final state of the span, either because the thread responded or because the session part is ending. Returns
     * an action that stops it. Do not hold a lock while running that, as it runs any span processors the app has added.
     */
    fun finish(endTimeMs: Long): () -> Unit {
        onStillBlocked(endTimeMs)
        return { token.stop(endTimeMs) }
    }

    private fun setIntervalCode(code: Int) {
        token.setSystemAttribute(EmbAnrAttributes.INTERVAL_CODE, code.toString())
    }
}
