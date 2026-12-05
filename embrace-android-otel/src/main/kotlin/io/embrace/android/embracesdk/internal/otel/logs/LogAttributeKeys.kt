package io.embrace.android.embracesdk.internal.otel.logs

/**
 * Keys the SDK keeps for itself on a log.
 */
object LogAttributeKeys {

    /** When the SDK saw a log whose timestamp was supplied by its caller: epoch nanoseconds as a decimal string. */
    const val OBSERVED_TIME: String = "emb.observed_time_unix_nano"
}
