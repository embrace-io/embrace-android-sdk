package io.embrace.android.embracesdk.internal.logs

/**
 * Enum representing the type of exception that occurred.
 * None is for a native android log, whether have or not an exception.
 * Handled or Unhandled are ONLY for Unity and Flutter handled and unhandled exceptions.
 */
internal enum class LogExceptionType(val value: String) {
    None("none"),
    Handled("handled"),
    Unhandled("unhandled"),
}
