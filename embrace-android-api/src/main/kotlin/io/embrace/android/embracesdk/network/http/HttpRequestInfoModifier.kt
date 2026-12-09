package io.embrace.android.embracesdk.network.http

/**
 * Alters the HTTP request info captured by network instrumentation before it is reported.
 */
public fun interface HttpRequestInfoModifier {

    /**
     * Modifies [info] in place. The underlying HTTP request is unaffected.
     */
    public fun modifyHttpRequestInfo(info: MutableHttpRequestInfo)
}
