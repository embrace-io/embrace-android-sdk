package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.utils.truncatedStacktraceText
import io.opentelemetry.kotlin.semconv.ExceptionAttributes

/**
 * The OTel semconv attributes that describe this [Throwable] on an exception span event.
 */
fun Throwable.toExceptionEventAttributes(): Map<String, Any> {
    // the canonical name where the class has one, else the binary name, as an anonymous class has no canonical name
    val type = runCatching { javaClass.canonicalName }.getOrNull() ?: javaClass.name

    // app-defined Throwables can override getMessage()/getStackTrace() with implementations that throw
    return try {
        buildMap {
            put(ExceptionAttributes.EXCEPTION_TYPE, type)
            message?.let { message ->
                put(ExceptionAttributes.EXCEPTION_MESSAGE, message)
            }
            put(ExceptionAttributes.EXCEPTION_STACKTRACE, truncatedStacktraceText())
        }
    } catch (ignored: Throwable) {
        mapOf(ExceptionAttributes.EXCEPTION_TYPE to type)
    }
}
