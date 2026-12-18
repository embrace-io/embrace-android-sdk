package io.embrace.android.embracesdk.internal.instrumentation.network

import io.embrace.android.embracesdk.internal.utils.NetworkUtils.getDomain
import io.embrace.android.embracesdk.internal.utils.NetworkUtils.stripUrl

/**
 * Whether the request ends after it starts and its URL's host is a dotted domain, an IP address or localhost. Any URL scheme
 * and status code is allowed.
 */
fun HttpNetworkRequest.isValid(): Boolean = endTime > startTime && getDomain(stripUrl(url)) != null
