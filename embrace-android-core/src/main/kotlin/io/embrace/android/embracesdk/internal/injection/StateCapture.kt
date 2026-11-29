package io.embrace.android.embracesdk.internal.injection

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.config.resolved.AppStateRendering
import io.embrace.android.embracesdk.internal.config.resolved.isAppStateEnabled
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.state.DeadProcessStateStamp
import io.embrace.android.embracesdk.internal.otel.state.StateAssociation
import io.embrace.android.embracesdk.internal.otel.state.StateEventLogger
import io.embrace.android.embracesdk.internal.state.DeadPartState
import io.embrace.android.embracesdk.internal.state.StateEventEmitter
import io.embrace.android.embracesdk.internal.state.StateJournalDelivery
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.worker.Worker
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.logging.Logger

/**
 * Everything that journals state, made together or not at all.
 */
class StateCapture(
    val recorder: StateRecorder,
    val association: StateAssociation,
    val eventEmitter: StateEventEmitter?,
    val journalDelivery: StateJournalDelivery,
) {

    /**
     * Gives the log about a native crash in the session part [sessionPartId] the state that part's dead process
     * recorded, or withdraws what was given when [deadState] is null.
     */
    fun stampNativeCrash(sessionPartId: String, deadState: DeadPartState?) {
        if (deadState == null) {
            association.clearNativeCrashStamp(sessionPartId)
        } else {
            association.stampNativeCrashOf(
                sessionPartId,
                DeadProcessStateStamp(deadState.lastListed, deadState.staleStates),
            )
        }
    }
}

/**
 * Creates the state capture components, or returns null if the feature is switched off. The config is read once, at SDK
 * start, and that includes the rendering that app-supplied OpenTelemetry processors and exporters see. If the app has
 * no such consumers, the components that serve them are not created.
 */
fun createStateCapture(
    configService: ConfigService,
    clock: Clock,
    telemetryService: InternalTelemetryService,
    errorHandler: ErrorHandler,
    externalOtelConfig: ExternalOtelConfig,
    workerThreadPool: WorkerThreadPool,
    loggerSupplier: () -> Logger,
    openTelemetrySupplier: () -> OpenTelemetry,
    processIdentifierProvider: () -> String,
): StateCapture? {
    val config = configService.config
    if (!config.isAppStateEnabled()) {
        return null
    }
    val receivesLogs =
        externalOtelConfig.getLogExporters().isNotEmpty() || externalOtelConfig.getLogRecordProcessors().isNotEmpty()
    val receivesSpans =
        externalOtelConfig.getSpanExporters().isNotEmpty() || externalOtelConfig.getSpanProcessors().isNotEmpty()
    val rendering = AppStateRendering.fromConfig(config.appState.rendering) ?: AppStateRendering.defaultFor(receivesLogs)
    val verbose = rendering == AppStateRendering.VERBOSE

    // the events are log records, so they are made only where something of the app's receives logs
    val eventEmitter = if (receivesLogs) {
        StateEventEmitter(
            worker = workerThreadPool.backgroundWorker(Worker.Background.StateEventWorker),
            logger = StateEventLogger(loggerSupplier, openTelemetrySupplier),
            clock = clock,
            verbose = verbose,
            processIdentifierProvider = processIdentifierProvider,
            telemetryService = telemetryService,
            errorHandler = errorHandler,
        )
    } else {
        null
    }
    val recorder = StateRecorder(clock, telemetryService, eventEmitter)
    return StateCapture(
        recorder = recorder,
        association = StateAssociation(
            snapshots = recorder.snapshots,
            appReceivesLogs = receivesLogs,
            appReceivesSpans = receivesSpans,
            verbose = verbose,
        ),
        eventEmitter = eventEmitter,
        journalDelivery = StateJournalDelivery(telemetryService, errorHandler),
    )
}
