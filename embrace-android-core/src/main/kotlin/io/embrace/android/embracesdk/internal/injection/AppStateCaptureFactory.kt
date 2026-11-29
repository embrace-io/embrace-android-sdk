package io.embrace.android.embracesdk.internal.injection

import io.embrace.android.embracesdk.internal.capture.state.StateDelivery
import io.embrace.android.embracesdk.internal.capture.state.StateEventEmitter
import io.embrace.android.embracesdk.internal.capture.state.StateEventRecord
import io.embrace.android.embracesdk.internal.capture.state.StateRecorder
import io.embrace.android.embracesdk.internal.capture.state.StateReplay
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.state.OtelStateCapture
import io.embrace.android.embracesdk.internal.otel.state.StateContextKeys
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.internal.state.StateRendering
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import java.util.concurrent.TimeUnit

/**
 * State recorded by the recorder, with what records it, what delivers it and what the OpenTelemetry pipeline does with it.
 */
class AppStateCapture(
    val recorder: StateRecorder,
    val otel: OtelStateCapture,
    val delivery: StateDelivery,
    val rendering: StateRendering?,

    /**
     * When the process started, on the SDK's clock: the earliest time a report may carry.
     */
    val processStartMs: Long,
)

/**
 * Builds the state recorder and its collaborators, or returns null when unsupported: the feature switch is off,
 * state capture is disabled, session parts are not stored as separate files, or the SDK does not use the Kotlin
 * OpenTelemetry implementation. Evaluated once at SDK startup.
 */
@Suppress("LongParameterList")
fun createAppStateCapture(
    configService: ConfigService,
    useKotlinSdk: Boolean,
    externalOtelConfig: ExternalOtelConfig,
    clock: Clock,
    processStartMs: Long,
    telemetryService: InternalTelemetryService,
    errorHandler: ErrorHandler,
    replayWorker: () -> BackgroundWorker,
    emitter: () -> StateEventEmitter,
    processIdentifier: () -> String,
): AppStateCapture? {
    val config = configService.config
    val switchedOn = config.autoDataCapture.stateV2Enabled && config.autoDataCapture.stateCaptureEnabled
    if (!switchedOn || !config.persistence.multiFileEnabled || !useKotlinSdk) {
        return null
    }
    val receivesLogs = externalOtelConfig.getLogRecordProcessors().isNotEmpty() || externalOtelConfig.getLogExporters().isNotEmpty()
    val receivesSpans = externalOtelConfig.getSpanProcessors().isNotEmpty() || externalOtelConfig.getSpanExporters().isNotEmpty()
    val rendering = when {
        !receivesLogs && !receivesSpans -> null
        else -> StateRendering.fromConfigValue(config.autoDataCapture.appStateRendering)
            ?: if (receivesLogs) StateRendering.ASSOCIATION else StateRendering.VERBOSE
    }
    val replay = if (receivesLogs) {
        StateReplay(
            worker = replayWorker(),
            emitter = { emitter().emit(it) },
            verbose = rendering == StateRendering.VERBOSE,
            processIdentifier = processIdentifier,
            clock = clock,
            errorHandler = errorHandler,
            telemetryService = telemetryService,
        )
    } else {
        null
    }
    val recorder = StateRecorder(clock, telemetryService, errorHandler, replay)
    val otel = OtelStateCapture(
        reader = recorder,
        appReceivesLogs = receivesLogs,
        verboseSpans = rendering == StateRendering.VERBOSE && receivesSpans,
    )
    return AppStateCapture(recorder, otel, StateDelivery(otel, telemetryService, errorHandler), rendering, processStartMs)
}

/**
 * Emits an event of the replay through the SDK's logger, marked in its context so that it reaches the app's own log
 * processors and exporters and never Embrace's payload.
 */
class OtelStateEventEmitter(
    private val loggerSupplier: () -> Logger,
    private val openTelemetrySupplier: () -> OpenTelemetry,
) : StateEventEmitter {

    override fun emit(event: StateEventRecord) {
        val context = openTelemetrySupplier().context.root().set(StateContextKeys.STATE_EVENT, true)
        loggerSupplier().emit(
            body = null,
            eventName = event.eventName,
            timestamp = TimeUnit.MILLISECONDS.toNanos(event.timeMs),
            observedTimestamp = TimeUnit.MILLISECONDS.toNanos(event.observedTimeMs),
            context = context,
            severityNumber = SeverityNumber.INFO,
            severityText = "INFO",
        ) {
            event.stringAttributes.forEach { (key, value) -> setStringAttribute(key, value) }
            setLongAttribute(AppStateKeys.SEQ, event.seq)
        }
    }
}
