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
 * for ANRs only because we need a mechanism of reducing the stacktrace samples and the longest N intervals are considered
 * to have the most meaningful data.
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
     */
    fun onStillBlocked(timeMs: Long) {
        token.setSystemAttribute(EmbAnrAttributes.LAST_KNOWN_TIME_UNIX_NANO, timeMs.millisToNanos().toString())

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
     * Records the final state of the span, either because the thread responded or because the session part is ending.
     */
    fun finish(endTimeMs: Long): () -> Unit {
        onStillBlocked(endTimeMs)
        return { token.stop(endTimeMs) }
    }

    private fun setIntervalCode(code: Int) {
        token.setSystemAttribute(EmbAnrAttributes.INTERVAL_CODE, code.toString())
    }
}
