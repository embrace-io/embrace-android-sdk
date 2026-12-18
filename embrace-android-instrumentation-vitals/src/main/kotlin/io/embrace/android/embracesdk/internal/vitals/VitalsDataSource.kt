package io.embrace.android.embracesdk.internal.vitals

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.SessionPartChangeListener
import io.embrace.android.embracesdk.internal.arch.SessionPartEndListener
import io.embrace.android.embracesdk.internal.arch.datasource.DataSourceImpl
import io.embrace.android.embracesdk.internal.arch.limits.UpToLimitStrategy
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.vitals.FocalMomentEnd
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import io.embrace.android.embracesdk.internal.vitals.screenload.ScreenLoadResult

/**
 * Owns the OS plumbing for the vitals, and records each reported focal moment and screen load as a span.
 */
internal class VitalsDataSource(
    private val args: InstrumentationArgs,
) : DataSourceImpl(
    args = args,
    // Vitals emits a span per reported focal moment and per navigation, so it needs a ceiling: an unlimited source would
    // exhaust the session's shared internal-span budget and starve other instrumentation. Reset per session part.
    limitStrategy = UpToLimitStrategy(args.configService.config.vitals::spanLimit),
    instrumentationName = "vitals_data_source",
),
    SessionPartEndListener,
    SessionPartChangeListener {

    // Created with the data source, not when capture is enabled, so the session part and screen writers can still read it while
    // capture is disabled.
    @VisibleForTesting
    internal val vitalsCollector = VitalsCollector(args.eventBus)

    private val sessionPartVitals = SessionPartVitalsWriter(
        collector = vitalsCollector,
        destination = destination,
        processStateTracker = args.processStateTracker,
        reportThresholds = SessionPartVitalsWriter.reportThresholds(
            config = args.configService.config.vitals,
            responsivenessEnabled = args.configService.config.autoDataCapture.interactionResponsivenessCaptureEnabled,
        ),
    )
    private val screenFrameCounts = ScreenFrameCountsSource(vitalsCollector)

    private val refreshRate = DisplayRefreshRateTracker(
        displayManager = args.systemService(Context.DISPLAY_SERVICE),
        errorHandler = args.errorHandler,
        jankHeuristicMultiplier = args.configService.config.vitals.jankHeuristicMultiplier,
        versionChecker = args.versionChecker,
    )

    // Records each reported focal moment as a span, with the attributes that other handlers set on its end.
    private val focalMomentSpanRecorder = EventHandler(::recordFocalMomentSpan)

    // What runs while data capture is enabled, or null while it isn't.
    @Volatile
    private var capture: VitalsDataCapture? = null

    @VisibleForTesting
    internal val vitalsScheduler: HandlerVitalsScheduler? get() = capture?.scheduler

    override fun onDataCaptureEnabled() {
        sessionPartVitals.onSessionPartStart()
        val capture = VitalsDataCapture(
            args = args,
            collector = vitalsCollector,
            refreshRate = refreshRate,
            focalMomentSpanRecorder = focalMomentSpanRecorder,
            emitScreenLoadResult = ::emitScreenLoadResult,
        )
        this.capture = capture
        capture.subscribe()
        args.navigationTrackingService.addScreenAttributesSource(screenFrameCounts)
    }

    override fun onDataCaptureDisabled() {
        capture?.close()
        capture = null
    }

    override fun onPreSessionEnd() = sessionPartVitals.onSessionPartEnd()

    override fun onPostSessionChange() = sessionPartVitals.onSessionPartStart()

    @WorkerThread
    private fun recordFocalMomentSpan(end: FocalMomentEnd) {
        if (!end.reported) {
            return
        }
        captureTelemetry {
            recordCompletedSpan(
                name = "focal-moment",
                startTimeMs = end.startEpochMs,
                endTimeMs = end.startEpochMs + (end.endUptimeNanos - end.startUptimeNanos).nanosToMillis(),
                type = EmbType.Performance.FocalMoment,
                private = true,
                attributes = SchemaType.FocalMoment(
                    type = end.type.name.lowercase(),
                    outcome = end.outcome.name.lowercase(),
                    vitals = end.writtenAttributes(),
                ).attributes(),
            )
        }
    }

    private fun emitScreenLoadResult(result: ScreenLoadResult) {
        if (!args.configService.config.autoDataCapture.screenLoadCaptureEnabled) {
            return
        }

        captureTelemetry {
            recordCompletedSpan(
                name = "screen-load",
                startTimeMs = result.startTimeMs,
                endTimeMs = result.startTimeMs + result.durationMs,
                type = EmbType.Performance.ScreenLoad,
                private = true,
                attributes = SchemaType.ScreenLoad(
                    screenName = result.screenName,
                    outcome = result.outcome.value,
                    navStartDelayMs = result.navStartDelayMs,
                    navDurationMs = result.navDurationMs,
                    firstFrameDurationMs = result.firstFrameDurationMs,
                    idleThresholdMs = result.idleThresholdMs,
                    timeoutMs = result.timeoutMs,
                    navTimeoutMs = result.navTimeoutMs,
                ).attributes(),
            )
        }
    }
}
