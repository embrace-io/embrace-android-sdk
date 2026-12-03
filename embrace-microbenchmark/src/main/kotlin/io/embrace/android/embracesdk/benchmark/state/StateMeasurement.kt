package io.embrace.android.embracesdk.benchmark.state

/**
 * One measured figure: what [scenario] cost for each operation, with [stateCount] states captured in [mode]. A figure
 * that was not measured is -1.
 */
internal data class StateMeasurement(
    val scenario: String,
    val mode: String,
    val stateCount: Int,
    val objectsPerOperation: Double,
    val bytesAllocatedPerOperation: Double,
    val bytesWrittenPerOperation: Double,
)
