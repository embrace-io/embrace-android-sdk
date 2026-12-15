package io.embrace.android.embracesdk.internal.network

import io.embrace.android.embracesdk.network.CompletedNetworkRequestDsl
import io.embrace.android.embracesdk.network.NetworkRequestDsl
import io.embrace.android.embracesdk.network.http.HttpMethod
import io.embrace.android.embracesdk.network.http.NetworkCaptureInfo

/**
 * Implements every network request scope so recording a request allocates one object. Calling completed or
 * incomplete clears the outcome properties set by any earlier call, so only the last one called is kept. A
 * request where neither was called has no outcome, so [build] returns null and nothing is recorded.
 */
internal class EmbraceNetworkRequestDsl(
    private val url: String,
    private val httpMethod: HttpMethod,
    private val startTimeMs: Long,
    private val endTimeMs: Long,
) : NetworkRequestDsl, CompletedNetworkRequestDsl {

    var traceId: String? = null
    override var w3cTraceparent: String? = null
    override var networkCaptureInfo: NetworkCaptureInfo? = null
    private var statusCode: Int? = null
    override var bytesSent: Long? = null
    override var bytesReceived: Long? = null
    private var errorType: String? = null
    private var errorMessage: String? = null

    override fun completed(statusCode: Int, action: (CompletedNetworkRequestDsl.() -> Unit)?) {
        errorType = null
        errorMessage = null
        bytesSent = null
        bytesReceived = null
        this.statusCode = statusCode
        action?.invoke(this)
    }

    override fun incomplete(errorType: String, errorMessage: String) {
        statusCode = null
        bytesSent = null
        bytesReceived = null
        this.errorType = errorType
        this.errorMessage = errorMessage
    }

    fun build(): EmbraceNetworkRequest? = if (statusCode == null && errorType == null) {
        null
    } else {
        EmbraceNetworkRequest(
            url = url,
            httpMethod = httpMethod.name.uppercase(),
            startTime = startTimeMs,
            endTime = endTimeMs,
            bytesSent = bytesSent,
            bytesReceived = bytesReceived,
            responseCode = statusCode,
            errorType = errorType,
            errorMessage = errorMessage,
            traceId = traceId,
            w3cTraceparent = w3cTraceparent,
            networkCaptureData = networkCaptureInfo,
        )
    }
}
