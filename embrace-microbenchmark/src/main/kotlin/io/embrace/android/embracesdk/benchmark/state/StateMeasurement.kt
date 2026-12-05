package io.embrace.android.embracesdk.benchmark.state

/**
 * One figure a benchmark of state capture measured: the median of what one [scenario] operation allocated on its own thread, for
 * v1 or a mode of v2 ([variant]), with [states] states and, where it matters, [changesBefore] changes made before it.
 */
data class StateMeasurement(
    val scenario: String,
    val variant: String,
    val states: Int,
    val changesBefore: Int?,
    val allocated: Long,
    val unit: String,
) {
    override fun toString(): String =
        "scenario=$scenario variant=$variant states=$states changes=${changesBefore ?: "-"} allocated=$allocated unit=$unit"
}
