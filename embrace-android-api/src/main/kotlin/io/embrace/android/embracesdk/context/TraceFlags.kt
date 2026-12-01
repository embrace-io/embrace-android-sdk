package io.embrace.android.embracesdk.context

import io.embrace.android.embracesdk.annotation.InternalApi

/**
 * Details about a trace.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface TraceFlags {

    /**
     * True if the trace is sampled.
     */
    public val isSampled: Boolean

    /**
     * True if the trace ID is random.
     */
    public val isRandom: Boolean
}
