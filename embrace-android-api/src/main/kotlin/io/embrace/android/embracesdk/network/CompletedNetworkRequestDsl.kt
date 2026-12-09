package io.embrace.android.embracesdk.network

import io.embrace.android.embracesdk.annotation.InternalApi

/**
 * Sets the optional properties of a network request where a HTTP response was returned.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
@NetworkRequestDslMarker
public interface CompletedNetworkRequestDsl {

    /**
     * The number of bytes sent.
     */
    public var bytesSent: Long?

    /**
     * The number of bytes received.
     */
    public var bytesReceived: Long?
}
