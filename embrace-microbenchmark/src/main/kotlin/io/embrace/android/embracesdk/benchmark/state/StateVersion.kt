package io.embrace.android.embracesdk.benchmark.state

/**
 * Which way of capturing state a benchmark runs: a span for each state in each part, or one recorder and a journal.
 */
enum class StateVersion {
    V1,
    V2,
}
