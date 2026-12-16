package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.internal.arch.datasource.SpanEvent
import io.embrace.android.embracesdk.internal.arch.datasource.SpanEventImpl
import io.embrace.android.embracesdk.internal.arch.stacktrace.ThreadSample
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.semconv.EmbAnrAttributes
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import io.opentelemetry.kotlin.semconv.JvmAttributes

/**
 * A thread blockage in progress, which can continue over several session parts. Not thread-safe.
 *
 * @param stacktraceSampler only used on the watchdog thread
 */
internal class ThreadBlockage(
    val startTimeMs: Long,
    val stacktraceSampler: ThreadStacktraceSampler,
) {

    private val mutableSamples = mutableListOf<SpanEvent>()
    private var lastThreadSample: ThreadSample? = null

    /**
     * Every sample taken during the blockage, whether or not it has been recorded on a span.
     */
    val samples: List<SpanEvent> = mutableSamples

    /**
     * Records the blockage in the current session part, or null if it isn't being recorded.
     */
    var span: ThreadBlockageSpan? = null

    /**
     * Adds a sample, without its thread details and stacktrace if they are all the same as the previous sample's, to reduce
     * the payload size.
     */
    fun addSample(metadata: ThreadSampleMetadata) {
        val attributes = buildMap {
            put("emb.type", SAMPLE_TYPE)
            put(EmbAnrAttributes.SAMPLE_OVERHEAD, metadata.sampleOverheadMs.millisToNanos().toString())
            put(EmbAnrAttributes.SAMPLE_CODE, if (metadata.sample == null) CODE_SAMPLE_LIMIT_REACHED else CODE_DEFAULT)
            metadata.sample?.takeIf { it != lastThreadSample }?.let { thread ->
                lastThreadSample = thread
                put(JvmAttributes.JVM_THREAD_STATE, thread.state.toString())
                put(EmbAnrAttributes.THREAD_PRIORITY, thread.priority.toString())
                put(EmbAnrAttributes.FRAME_COUNT, thread.frameCount.toString())
                thread.lines?.let { put(ExceptionAttributes.EXCEPTION_STACKTRACE, it.joinToString("\n")) }
            }
        }
        mutableSamples.add(SpanEventImpl(SAMPLE_TYPE, metadata.sampleTimeMs.millisToNanos(), attributes))
    }

    private companion object {
        private const val SAMPLE_TYPE = "perf.thread_blockage_sample"
        private const val CODE_DEFAULT = "0"
        private const val CODE_SAMPLE_LIMIT_REACHED = "1"
    }
}
