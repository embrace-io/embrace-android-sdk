package io.embrace.android.embracesdk.network

import io.embrace.android.embracesdk.annotation.InternalApi

/**
 * Sets the properties of a network request where a HTTP response was returned.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
@NetworkRequestDslMarker
public interface CompletedNetworkRequestDsl {

    /**
     * The response status of the request. Must be in the range 100 to 599.
     */
    public var statusCode: Int?

    /**
     * The number of bytes sent.
     */
    public var bytesSent: Long?

    /**
     * The number of bytes received.
     */
    public var bytesReceived: Long?
}
