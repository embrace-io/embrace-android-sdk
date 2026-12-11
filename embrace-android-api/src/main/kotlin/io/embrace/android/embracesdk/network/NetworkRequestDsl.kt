package io.embrace.android.embracesdk.network

import io.embrace.android.embracesdk.annotation.InternalApi
import io.embrace.android.embracesdk.network.http.NetworkCaptureInfo

/**
 * Sets the optional properties of a network request recorded with
 * [io.embrace.android.embracesdk.api.NetworkRequestApi.recordNetworkRequest].
 *
 * Call [completed] when a HTTP response was returned, or [incomplete] when the request failed without one,
 * e.g. due to a connection error. Only the last of these calls is kept. A request where neither is called is not
 * recorded.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
@NetworkRequestDslMarker
public interface NetworkRequestDsl {

    /**
     * Optional W3C-compliant traceparent representing the network call that is being recorded.
     */
    public var w3cTraceparent: String?

    /**
     * Network capture info for the request.
     */
    public var networkCaptureInfo: NetworkCaptureInfo?

    /**
     * Marks the request as one where a HTTP response with [statusCode] was returned. [statusCode] must be in the
     * range 100 to 599.
     */
    public fun completed(statusCode: Int, action: (CompletedNetworkRequestDsl.() -> Unit)? = null)

    /**
     * Marks the request as one where no HTTP response was returned, e.g. due to a connection error. [errorType] describes
     * the error, e.g. an exception class name, and [errorMessage] gives its details.
     */
    public fun incomplete(errorType: String, errorMessage: String)
}
