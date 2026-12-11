package io.embrace.android.embracesdk.otel.java

import android.util.Log
import io.embrace.android.embracesdk.context.SpanContext
import io.embrace.android.embracesdk.internal.otel.spans.invalidEmbraceSpanContext
import io.embrace.android.embracesdk.internal.otel.spans.toEmbraceSpanContext
import io.opentelemetry.kotlin.aliases.OtelJavaSpanContext
import io.opentelemetry.kotlin.tracing.toOtelKotlinSpanContext

/**
 * Returns a copy of this OTel Java span context that can be used as a parent or link in the Embrace API, for example
 * the context of a span created with the OTel Java API, or one extracted from a remote `traceparent`. Returns an
 * invalid context if it can't be adapted.
 */
public fun OtelJavaSpanContext.toEmbraceSpanContext(): SpanContext = try {
    toOtelKotlinSpanContext().toEmbraceSpanContext()
} catch (exc: Throwable) {
    Log.w("Embrace", "Failed to adapt OTel Java span context", exc)
    invalidEmbraceSpanContext
}
