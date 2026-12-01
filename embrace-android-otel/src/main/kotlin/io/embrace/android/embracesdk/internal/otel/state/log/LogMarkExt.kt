package io.embrace.android.embracesdk.internal.otel.state.log

import io.opentelemetry.kotlin.context.Context

fun Context.logMark(): LogMark? = get(LogMark.key)

fun Context.withLogMark(mark: LogMark): Context = set(LogMark.key, mark)
