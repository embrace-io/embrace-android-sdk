package io.embrace.android.embracesdk.network.http

/**
 * Modifies the information about an HTTP request that Embrace's network instrumentation captures, before it is recorded.
 */
public fun interface HttpRequestInfoModifier {

    /**
     * Modifies [info] in place. Changes only affect the telemetry Embrace records, not the request itself.
     */
    public fun modifyHttpRequestInfo(info: MutableHttpRequestInfo)
}
