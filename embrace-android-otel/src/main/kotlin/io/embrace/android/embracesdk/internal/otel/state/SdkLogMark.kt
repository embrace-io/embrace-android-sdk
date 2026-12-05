package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.snapshot.DeadProcessStamp
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey

/**
 * What the SDK says of a log it makes itself, carried by the context of its emit call. An unmarked record is one
 * the app made, whatever its attributes or its logger's name say: an app can set those, and cannot set this.
 *
 * @param givenTime whether whoever logged it gave the log a time, to stand in for its logging moment
 * @param aboutProcess what an earlier process left, for a log written about that process, or null for a log
 * about this one
 */
class SdkLogMark(
    val givenTime: Boolean,
    val aboutProcess: DeadProcessStamp?,
) {
    companion object {
        val KEY: ContextKey<SdkLogMark> = createContextKey("emb-sdk-log")
    }
}
