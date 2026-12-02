package io.embrace.android.embracesdk.benchmark.state

/**
 * One figure: what one operation of [scenario] allocated on the thread that ran it, with [states] states, and where the
 * operation leaves bytes behind, how many.
 */
class StateMeasurement(
    val scenario: String,
    val variant: String,
    val states: Int,
    val detail: String,
    val allocationsPerOperation: Double,
    val allocatedBytesPerOperation: Double,
    val bytesWritten: Long = -1,
) {
    fun toRow(): String = listOf(
        scenario,
        variant,
        states,
        detail,
        if (allocationsPerOperation < 0) NOT_KNOWN else "%.2f".format(allocationsPerOperation),
        if (allocatedBytesPerOperation < 0) NOT_KNOWN else "%.1f".format(allocatedBytesPerOperation),
        if (bytesWritten < 0) NOT_KNOWN else bytesWritten,
    ).joinToString("\t")

    companion object {
        const val HEADER = "scenario\tvariant\tstates\tdetail\tallocations_per_op\tallocated_bytes_per_op\tbytes_written"
        private const val NOT_KNOWN = "n/a"
    }
}
