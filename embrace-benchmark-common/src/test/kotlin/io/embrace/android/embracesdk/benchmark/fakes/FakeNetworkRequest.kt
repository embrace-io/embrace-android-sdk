package io.embrace.android.embracesdk.benchmark.fakes

import io.embrace.android.embracesdk.network.CompletedNetworkRequestDsl
import io.embrace.android.embracesdk.network.NetworkRequestDsl
import io.embrace.android.embracesdk.network.http.HttpMethod
import io.embrace.android.embracesdk.network.http.NetworkCaptureInfo

internal class FakeNetworkRequest(
    val url: String,
    val httpMethod: HttpMethod,
    val startTime: Long,
    val endTime: Long,
) : NetworkRequestDsl, CompletedNetworkRequestDsl {
    override var w3cTraceparent: String? = null
    override var networkCaptureInfo: NetworkCaptureInfo? = null
    var statusCode: Int? = null
    override var bytesSent: Long? = null
    override var bytesReceived: Long? = null
    var errorType: String? = null
    var errorMessage: String? = null

    override fun completed(statusCode: Int, action: (CompletedNetworkRequestDsl.() -> Unit)?) {
        this.statusCode = statusCode
        action?.invoke(this)
    }

    override fun incomplete(errorType: String, errorMessage: String) {
        this.errorType = errorType
        this.errorMessage = errorMessage
    }
}
