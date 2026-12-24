package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.internal.arch.stacktrace.truncateStacktrace
import io.embrace.android.embracesdk.internal.clock.Clock
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.min

class ThreadStacktraceSampler(
    private val clock: Clock,
    private val targetThread: Thread,
    sampleLimit: Int,
    private val stacktraceFrameLimit: Int,
) {

    private val maxSamples = min(sampleLimit, MAX_SAMPLE_COUNT)
    private val samples: MutableList<ThreadSampleMetadata> = CopyOnWriteArrayList()

    /**
     * Takes a sample, unless the sample limit has been reached. Only the first [MAX_STACKTRACE_COUNT] have a stacktrace.
     */
    fun captureSample() {
        if (samples.size < maxSamples) {
            val sampleTimeMs = clock.now()
            val trace = if (samples.size < MAX_STACKTRACE_COUNT) {
                truncateStacktrace(
                    targetThread,
                    targetThread.stackTrace,
                    stacktraceFrameLimit,
                )
            } else {
                null
            }
            samples.add(
                ThreadSampleMetadata(
                    sample = trace,
                    sampleTimeMs = sampleTimeMs,
                    sampleOverheadMs = clock.now() - sampleTimeMs,
                ),
            )
        }
    }

    fun retrieveSampleMetadata() = samples.toList()

    private companion object {

        /**
         * Hard limit for the maximum number of samples to track in one instantiation, whatever
         * limit is configured.
         */
        private const val MAX_SAMPLE_COUNT = 1000

        /**
         * Hard limit for the number of samples with a stacktrace. Stacktraces make up nearly all of
         * the size of a sample, so this stays the same however many samples are configured.
         */
        private const val MAX_STACKTRACE_COUNT = 80
    }
}
