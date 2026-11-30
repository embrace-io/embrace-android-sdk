package io.embrace.android.embracesdk.internal.otel.logs

import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey

/**
 * Keys the SDK sets on the context it emits its own logs in.
 */
object LogContextKeys {

    /**
     * Set to true on the context of one of the SDK's own logs whose caller passed an explicit timestamp, and absent
     * otherwise.
     */
    val GIVEN_TIME: ContextKey<Boolean> = createContextKey("emb-log-given-time")
}
