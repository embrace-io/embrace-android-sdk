package io.embrace.android.embracesdk.internal.otel

import io.embrace.android.embracesdk.internal.payload.Span.Status
import io.opentelemetry.kotlin.tracing.StatusCode
import io.opentelemetry.kotlin.tracing.StatusData

fun StatusCode.toEmbracePayload(): Status = when (this) {
    StatusCode.ERROR -> Status.Error
    StatusCode.OK -> Status.Ok
    StatusCode.UNSET -> Status.Unset
}

fun StatusData.toEmbracePayload(): Status = when (this) {
    is StatusData.Error -> Status.Error
    StatusData.Ok -> Status.Ok
    StatusData.Unset -> Status.Unset
}
