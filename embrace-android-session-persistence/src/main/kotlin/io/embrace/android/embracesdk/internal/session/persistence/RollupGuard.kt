package io.embrace.android.embracesdk.internal.session.persistence

/**
 * Decides when a file has grown enough to be worth rolling up.
 *
 * A rollup rewrites the whole file but may find little to remove, so passing [thresholdBytes] is not
 * enough on its own: the file must also have grown by [minGrowthBytes] since the last attempt.
 */
internal class RollupGuard(
    private val thresholdBytes: Long = ROLLUP_THRESHOLD_BYTES,
    private val minGrowthBytes: Long = MIN_ROLLUP_GROWTH_BYTES,
) {

    private var lastAttemptBytes = 0L

    /** Whether a file that would reach [sizeBytes] should be rolled up. */
    fun allows(sizeBytes: Long): Boolean =
        sizeBytes > thresholdBytes && sizeBytes - lastAttemptBytes >= minGrowthBytes

    /** Records that a rollup was attempted and left the file at [sizeBytes]. */
    fun onAttempt(sizeBytes: Long) {
        lastAttemptBytes = sizeBytes
    }
}
