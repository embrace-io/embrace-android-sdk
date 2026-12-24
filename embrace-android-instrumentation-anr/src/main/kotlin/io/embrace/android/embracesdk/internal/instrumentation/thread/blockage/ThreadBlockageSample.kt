package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.internal.arch.stacktrace.ThreadSample

/**
 * Holds thread data taken during an [ThreadBlockageInterval].
 */
data class ThreadBlockageSample(

    /**
     * The timestamp in milliseconds at which this sample was captured
     */
    val timestamp: Long,

    /**
     * Thread metadata captured during a sample. Frames live in [stacktrace], not [ThreadSample.lines].
     */
    val threadSample: ThreadSample?,

    /**
     * The newline-joined stack frames, shared with the mapped span event.
     */
    val stacktrace: String? = null,

    /**
     * The overhead in milliseconds associated with capturing thread traces for this sample
     */
    val sampleOverheadMs: Long?,

    /**
     * The status code of the sample.
     */
    val code: Int? = CODE_DEFAULT,
) {

    companion object {
        const val CODE_DEFAULT: Int = 0
        const val CODE_STACKTRACE_LIMIT_REACHED: Int = 1
    }
}
