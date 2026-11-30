package io.embrace.android.embracesdk.internal.network.http

import io.embrace.android.embracesdk.network.http.NetworkCaptureInfo

/**
 * The additional data captured if network body capture is enabled for the URL
 */
@Deprecated("Use NetworkCaptureInfo instead.")
public data class NetworkCaptureData(
    override val requestHeaders: Map<String, String>?,
    override val requestQueryParams: String?,
    override val capturedRequestBody: ByteArray?,
    override val responseHeaders: Map<String, String>?,
    override val capturedResponseBody: ByteArray?,
    override val dataCaptureErrorMessage: String? = null,
) : NetworkCaptureInfo {
    val requestBodySize: Int
        get() = capturedRequestBody?.size ?: 0

    val responseBodySize: Int
        get() = capturedResponseBody?.size ?: 0
}
