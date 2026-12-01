package io.embrace.android.embracesdk.internal.state

/**
 * Whether this key is one only the SDK may write on a log or a span.
 */
fun String.isReservedStateKey(): Boolean = startsWith(StateKeys.PREFIX)
