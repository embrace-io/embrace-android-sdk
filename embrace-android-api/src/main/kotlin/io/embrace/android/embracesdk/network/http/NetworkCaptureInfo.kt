package io.embrace.android.embracesdk.network.http

import io.embrace.android.embracesdk.annotation.InternalApi

/**
 * The additional data captured for a network request when network body capture is enabled for its URL.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface NetworkCaptureInfo {

    /**
     * The request's headers.
     */
    public val requestHeaders: Map<String, String>?

    /**
     * The request's query string.
     */
    public val requestQueryParams: String?

    /**
     * The captured request body.
     */
    public val capturedRequestBody: ByteArray?

    /**
     * The response's headers.
     */
    public val responseHeaders: Map<String, String>?

    /**
     * The captured response body.
     */
    public val capturedResponseBody: ByteArray?

    /**
     * Describes why capturing the data failed, or null if it succeeded.
     */
    public val dataCaptureErrorMessage: String?
        get() = null
}
