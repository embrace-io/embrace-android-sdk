package io.embrace.android.embracesdk.otel.kotlin

import android.util.Log
import io.embrace.android.embracesdk.context.SpanContext
import io.embrace.android.embracesdk.internal.otel.spans.copyToEmbraceSpanContext
import io.embrace.android.embracesdk.internal.otel.spans.invalidEmbraceSpanContext

/**
 * Returns a copy of this OTel span context that can be used as a parent or link in the Embrace API, for example the
 * context of a span created with the OTel API, or one extracted from a remote `traceparent`. Returns an invalid
 * context if it can't be adapted.
 */
public fun io.opentelemetry.kotlin.tracing.SpanContext.toEmbraceSpanContext(): SpanContext = try {
    copyToEmbraceSpanContext()
} catch (exc: Throwable) {
    Log.w("Embrace", "Failed to adapt OTel span context", exc)
    invalidEmbraceSpanContext
}
