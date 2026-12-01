package io.embrace.android.embracesdk.internal.instance

import android.os.Build
import android.os.Process
import android.os.SystemClock
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.config.instrumented.schema.StateRendering
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.state.StateOtel
import io.embrace.android.embracesdk.internal.otel.state.StateReplay
import io.embrace.android.embracesdk.internal.resurrection.StateJournalDelivery
import io.embrace.android.embracesdk.internal.session.orchestrator.StateJournals
import io.embrace.android.embracesdk.internal.state.StateBus
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateV2Context
import io.embrace.android.embracesdk.internal.state.journal.JournalReader
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.logging.Logger

/**
 * Everything the second version of state capture needs, created once as the SDK starts in a process where it runs.
 */
internal class StateV2Runtime(
    val recorder: StateRecorder,
    val counter: StateCounter,
    val context: StateV2Context,
    val otel: StateOtel,
    val replay: StateReplay?,
    val journals: StateJournals,
    val delivery: StateJournalDelivery,
) {
    /**
     * Makes the recorder the handler of both state channels. Must happen before any data source starts capture.
     */
    fun listenOn(eventBus: EventBus) {
        eventBus.addHandler(StateBus.DECLARATION, recorder::onDeclaration)
        eventBus.addHandler(StateBus.UPDATE, recorder::onUpdate)
    }
}

@Suppress("LongParameterList")
internal fun createStateV2Runtime(
    clock: Clock,
    sdkStartTimeMs: Long,
    telemetryService: InternalTelemetryService,
    errorHandler: ErrorHandler,
    externalOtelConfig: ExternalOtelConfig,
    rendering: StateRendering?,
    replayWorker: BackgroundWorker,
    loggerProvider: () -> Logger,
    processIdentifierProvider: () -> String,
): StateV2Runtime {
    val counter = StateCounter { kind -> telemetryService.trackAppliedLimit(kind, AppliedLimitType.DROP) }
    val recorder = StateRecorder(clock, counter)
    val logReceivers = externalOtelConfig.getLogExporters().isNotEmpty() ||
        externalOtelConfig.getLogRecordProcessors().isNotEmpty()
    val spanReceivers = externalOtelConfig.getSpanExporters().isNotEmpty() ||
        externalOtelConfig.getSpanProcessors().isNotEmpty()
    val verbose = when (rendering) {
        StateRendering.VERBOSE -> true
        StateRendering.ASSOCIATION -> false
        null -> !logReceivers && spanReceivers
    }
    val otel = StateOtel(recorder, verbose, logReceivers, spanReceivers)
    val replay = if (logReceivers) {
        StateReplay(
            worker = replayWorker,
            loggerProvider = loggerProvider,
            clock = clock,
            counter = counter,
            errorHandler = errorHandler,
            processIdentifier = processIdentifierProvider(),
            verbose = verbose,
        ).also { recorder.replay = it }
    } else {
        null
    }
    return StateV2Runtime(
        recorder = recorder,
        counter = counter,
        context = StateV2Context(processStartMs(clock, sdkStartTimeMs), counter),
        otel = otel,
        replay = replay,
        journals = StateJournals(recorder, counter, errorHandler, onProgress = { replay?.onJournalProgress(it) }),
        delivery = StateJournalDelivery(JournalReader(errorHandler), counter),
    )
}

/**
 * When the process started, on the SDK's clock: the platform's figure for the process starting, not for its start being
 * requested, and never later than the SDK's own start, which is also what is used where the platform has no figure.
 */
private fun processStartMs(clock: Clock, sdkStartTimeMs: Long): Long {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
        return sdkStartTimeMs
    }
    val start = try {
        val deviceStartMs = clock.now() - SystemClock.elapsedRealtime()
        deviceStartMs + Process.getStartElapsedRealtime()
    } catch (ignored: Throwable) {
        sdkStartTimeMs
    }
    return minOf(start, sdkStartTimeMs)
}
