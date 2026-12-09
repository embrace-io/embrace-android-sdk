package io.embrace.android.embracesdk.internal.perfetto.trace

internal enum class TraceFormat(val label: String) {
    Perfetto("perfetto trace"),
    Unknown("not a perfetto trace"),
}
