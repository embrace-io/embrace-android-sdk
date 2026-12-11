package io.embrace.android.embracesdk.internal.instrumentation.view

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.DataSourceImpl
import io.embrace.android.embracesdk.internal.arch.datasource.SpanToken
import io.embrace.android.embracesdk.internal.arch.limits.UpToLimitStrategy
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType

/**
 * Captures view spans, started either manually through the public API or automatically for activities when
 * [captureActivities] is on.
 *
 * Manual and automatic views are tracked apart, so a view of one kind is never ended by a call for the other kind,
 * even when both have the same name. Both kinds count against the same per-session-part limit. A manual view stays
 * open until its caller ends it, across activity stops and session parts, so the same limit also caps how many manual
 * views can be open at once.
 */
class ViewDataSource(
    args: InstrumentationArgs,
    captureActivities: Boolean,
) : DataSourceImpl(
    args = args,
    limitStrategy = UpToLimitStrategy { args.configService.config.breadcrumb.fragmentLimit },
    instrumentationName = "view_data_source",
) {

    private val lock = Any()
    private val manualViewSpans: MutableMap<String, SpanToken> = HashMap()
    private val automaticViewSpans: MutableMap<String, SpanToken> = HashMap()
    private val activityViewTracker: ActivityViewTracker? = if (captureActivities) {
        ActivityViewTracker(eventBus = args.eventBus, errorHandler = errorHandler, viewDataSource = this)
    } else {
        null
    }

    override fun onDataCaptureEnabled() {
        activityViewTracker?.subscribe()
    }

    override fun onDataCaptureDisabled() {
        activityViewTracker?.close()
    }

    /**
     * Starts a view span for [name], ending any open view of the same name and kind first.
     *
     * Returns true only if a recording span was started. A false return because of a limit or a span that could not
     * record has still ended the earlier view; a false return from a caught error may not have.
     */
    fun startView(name: String, isManual: Boolean): Boolean {
        if (name.isEmpty()) {
            return false
        }
        return errorHandler.guardSdkCode(SdkErrorType.DataSourceDataCaptureFail, false) {
            synchronized(lock) {
                val timestampMs = clock.now()
                val spans = spansFor(isManual)
                // The earlier view ends even when the limit stops a new one from starting.
                spans.stopAndRemove(name = name, endTimeMs = timestampMs)
                // Manual views end only when their caller ends them, so how many can be open at once is capped.
                val token = if (isManual && spans.size >= configService.config.breadcrumb.fragmentLimit) {
                    telemetryService.trackAppliedLimit(instrumentationName, AppliedLimitType.Drop)
                    null
                } else {
                    captureTelemetry(inputValidation = { true }, invalidInputCallback = {}) {
                        val schemaType = SchemaType.View(viewName = name, isManual = isManual)
                        startSpanCapture(
                            schemaType = schemaType,
                            startTimeMs = timestampMs,
                            name = schemaType.fixedObjectName,
                            parentSpanId = null,
                            parentTraceId = null,
                            // A view ends only when its caller ends it, never automatically when the app goes to the background.
                            autoTerminate = false,
                            private = false,
                            timeoutMs = null,
                        ).takeIf(SpanToken::isRecording)
                    }
                }
                token?.let { spans[name] = it }
                token != null
            }
        }
    }

    /**
     * Ends the open view span for [name] of the given kind, if there is one.
     *
     * Returns false only if [name] is empty or the call failed.
     */
    fun endView(name: String, isManual: Boolean): Boolean {
        if (name.isEmpty()) {
            return false
        }
        return errorHandler.guardSdkCode(SdkErrorType.DataSourceDataCaptureFail, false) {
            synchronized(lock) {
                spansFor(isManual).stopAndRemove(name = name, endTimeMs = clock.now())
            }
            true
        }
    }

    private fun spansFor(isManual: Boolean): MutableMap<String, SpanToken> =
        if (isManual) manualViewSpans else automaticViewSpans

    // Removed only after the span is stopped, so a call that throws first leaves the view for a later call to end.
    private fun MutableMap<String, SpanToken>.stopAndRemove(name: String, endTimeMs: Long) {
        get(name)?.let { span ->
            span.stop(endTimeMs = endTimeMs, errorCode = null)
            remove(name)
        }
    }
}
