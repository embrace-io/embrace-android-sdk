@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.api.delegate

import io.embrace.android.embracesdk.internal.api.NetworkRequestApi
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistry
import io.embrace.android.embracesdk.internal.instrumentation.network.HttpNetworkRequest
import io.embrace.android.embracesdk.internal.instrumentation.network.NetworkCaptureDataSource
import io.embrace.android.embracesdk.internal.instrumentation.network.NetworkRequestDataSource
import io.embrace.android.embracesdk.internal.network.EmbraceNetworkRequest
import io.embrace.android.embracesdk.internal.network.EmbraceNetworkRequestDsl
import io.embrace.android.embracesdk.internal.network.http.HttpRequestInfoModifierChain
import io.embrace.android.embracesdk.internal.network.parent.NetworkSpanParentService
import io.embrace.android.embracesdk.internal.session.orchestrator.SessionOrchestrator
import io.embrace.android.embracesdk.network.NetworkRequestDsl
import io.embrace.android.embracesdk.network.NetworkSpanParentProvider
import io.embrace.android.embracesdk.network.NetworkSpanParentToken
import io.embrace.android.embracesdk.network.http.HttpMethod
import io.embrace.android.embracesdk.network.http.HttpRequestInfoModifier
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.opentelemetry.kotlin.tracing.SpanContext
import io.embrace.android.embracesdk.network.EmbraceNetworkRequest as LegacyNetworkRequest

internal class NetworkRequestApiDelegate(
    private val registry: InstrumentationRegistry,
    private val httpRequestInfoModifierChain: HttpRequestInfoModifierChain,
    private val sessionOrchestrator: SessionOrchestrator,
    private val networkSpanParentService: Lazy<NetworkSpanParentService>,
) : NetworkRequestApi {

    override fun recordNetworkRequest(
        url: String,
        httpMethod: HttpMethod,
        startTimeMs: Long,
        endTimeMs: Long,
        action: NetworkRequestDsl.() -> Unit,
    ) {
        logNetworkRequest(EmbraceNetworkRequestDsl(url, httpMethod, startTimeMs, endTimeMs).apply(action).build())
    }

    /**
     * Overrides the interface default so the legacy trace ID, which the public DSL doesn't expose, is kept.
     */
    @Deprecated("Use recordNetworkRequest(url, httpMethod, startTimeMs, endTimeMs) instead.")
    override fun recordNetworkRequest(networkRequest: LegacyNetworkRequest) {
        val dsl = EmbraceNetworkRequestDsl(
            networkRequest.url,
            HttpMethod.fromString(networkRequest.httpMethod),
            networkRequest.startTime,
            networkRequest.endTime,
        ).apply {
            traceId = networkRequest.traceId
            w3cTraceparent = networkRequest.w3cTraceparent
            networkCaptureInfo = networkRequest.networkCaptureData
            val responseCode = networkRequest.responseCode
            if (responseCode != null) {
                completed(responseCode) {
                    bytesSent = networkRequest.bytesSent
                    bytesReceived = networkRequest.bytesReceived
                }
            } else {
                incomplete {
                    errorType = networkRequest.errorType
                    errorMessage = networkRequest.errorMessage
                }
            }
        }
        logNetworkRequest(dsl.build())
    }

    override fun addHttpRequestInfoModifier(modifier: HttpRequestInfoModifier) {
        httpRequestInfoModifierChain.add(modifier)
    }

    override fun removeHttpRequestInfoModifier(modifier: HttpRequestInfoModifier) {
        httpRequestInfoModifierChain.remove(modifier)
    }

    override fun setNetworkSpanParent(span: EmbraceSpan): NetworkSpanParentToken =
        networkSpanParentService.value.set(span)

    override fun setNetworkSpanParent(spanContext: SpanContext): NetworkSpanParentToken =
        networkSpanParentService.value.set(spanContext)

    // a token from a set can only exist once the service does
    override fun clearNetworkSpanParent(token: NetworkSpanParentToken): Boolean =
        networkSpanParentService.isInitialized() && networkSpanParentService.value.clear(token)

    override fun clearNetworkSpanParent() {
        if (networkSpanParentService.isInitialized()) {
            networkSpanParentService.value.clear()
        }
    }

    override fun setNetworkSpanParentProvider(provider: NetworkSpanParentProvider) {
        networkSpanParentService.value.setAppProvider(provider)
    }

    private fun logNetworkRequest(request: EmbraceNetworkRequest) {
        val req = request.toHttpNetworkRequest()
        val networkRequestDataSource = registry.findByType(NetworkRequestDataSource::class)
        val networkCaptureDataSource = registry.findByType(NetworkCaptureDataSource::class)
        networkRequestDataSource?.recordNetworkRequest(req)
        networkCaptureDataSource?.recordNetworkRequest(req)
        sessionOrchestrator.onSessionDataUpdate()
    }

    private fun EmbraceNetworkRequest.toHttpNetworkRequest(): HttpNetworkRequest {
        return HttpNetworkRequest(
            url = url,
            httpMethod = httpMethod,
            startTime = startTime,
            endTime = endTime,
            bytesSent = bytesSent,
            bytesReceived = bytesReceived,
            statusCode = responseCode,
            errorType = errorType,
            errorMessage = errorMessage,
            traceId = traceId,
            w3cTraceparent = w3cTraceparent,
            body = networkCaptureData?.let { data ->
                HttpNetworkRequest.HttpRequestBody(
                    requestHeaders = data.requestHeaders,
                    requestQueryParams = data.requestQueryParams,
                    capturedRequestBody = data.capturedRequestBody,
                    responseHeaders = data.responseHeaders,
                    capturedResponseBody = data.capturedResponseBody,
                    dataCaptureErrorMessage = data.dataCaptureErrorMessage,
                )
            },
        )
    }
}
