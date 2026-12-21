package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

/**
 * The status code of a thread blockage, which shows whether its samples were kept.
 */
object ThreadBlockageIntervalCode {
    const val DEFAULT: Int = 0
    const val SAMPLES_CLEARED: Int = 1
}
