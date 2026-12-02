package io.embrace.android.embracesdk.benchmark.state

/**
 * What a block allocated on the thread that ran it. A field is negative where the platform cannot say.
 */
data class Allocations(val count: Long, val bytes: Long)
