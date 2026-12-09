package io.embrace.android.embracesdk.context

import io.embrace.android.embracesdk.annotation.InternalApi

/**
 * Immutable vendor-specific key-value pairs that describe a trace.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface TraceState {

    /**
     * Returns the value for [key], or null if it is not present.
     */
    public fun get(key: String): String?

    /**
     * Returns the trace state as a map.
     */
    public fun asMap(): Map<String, String>
}
