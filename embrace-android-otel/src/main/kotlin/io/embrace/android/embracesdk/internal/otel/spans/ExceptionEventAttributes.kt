package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.internal.utils.truncatedStacktraceText
import io.opentelemetry.kotlin.semconv.ExceptionAttributes

/**
 * The attributes of an exception span event: the OTel semconv attributes that describe this [Throwable], then
 * [customAttributes]. The semconv attributes come first so that the event's attribute limit drops custom attributes
 * instead, and they win if a custom attribute has the same key.
 */
fun Throwable.toExceptionEventAttributes(customAttributes: Map<String, Any>): Map<String, Any> {
    val exceptionAttributes = semconvAttributes()
    // adding the exception attributes again restores any value a custom attribute replaced, without changing the order
    return exceptionAttributes + customAttributes + exceptionAttributes
}

private fun Throwable.semconvAttributes(): Map<String, Any> {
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
