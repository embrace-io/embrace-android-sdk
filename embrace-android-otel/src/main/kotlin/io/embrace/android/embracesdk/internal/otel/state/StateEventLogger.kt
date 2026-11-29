package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.ContextKey
import io.opentelemetry.kotlin.context.createContextKey
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber

/**
 * Context key flagging a log record as intended only for the app's own log processors and exporters. The flag lives in
 * the emission context rather than in the record's name or attributes, so an app-created log cannot be mistaken for one.
 */
internal val APP_RECEIVERS_ONLY_KEY: ContextKey<Boolean> = createContextKey("embrace-app-receivers-only")

internal fun Context.isForAppReceiversOnly(): Boolean = get(APP_RECEIVERS_ONLY_KEY) == true

/**
 * Emits state change events to the app's own log consumers. Each is an OpenTelemetry log carrying an event name, with no
 * body or span context, and it is never added to Embrace's payload. The app's log processors execute on the thread that
 * calls [emit].
 */
class StateEventLogger(
    private val loggerSupplier: () -> Logger,
    private val openTelemetrySupplier: () -> OpenTelemetry,
) {

    private val context: Context by lazy {
        openTelemetrySupplier().context.root().set(APP_RECEIVERS_ONLY_KEY, true)
    }

    /**
     * Emits an event named [eventName] that happened at [timeMs] and is being made at [observedTimeMs].
     */
    fun emit(eventName: String, timeMs: Long, observedTimeMs: Long, attributes: AttributesMutator.() -> Unit) {
        loggerSupplier().emit(
            eventName = eventName,
            timestamp = timeMs.millisToNanos(),
            observedTimestamp = observedTimeMs.millisToNanos(),
            context = context,
            severityNumber = SeverityNumber.INFO,
            severityText = INFO_TEXT,
            attributes = attributes,
        )
    }

    private companion object {
        const val INFO_TEXT = "INFO"
    }
}
