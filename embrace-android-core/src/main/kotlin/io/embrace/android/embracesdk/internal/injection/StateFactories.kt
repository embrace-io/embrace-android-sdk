package io.embrace.android.embracesdk.internal.injection

import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.state.replay.StateEventReplay
import io.embrace.android.embracesdk.internal.state.replay.StateReplay
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.opentelemetry.kotlin.logging.Logger

fun createStateEventReplay(
    worker: BackgroundWorker,
    loggerSupplier: Provider<Logger>,
    clock: Clock,
    processIdentifier: Provider<String>,
    showAllValues: Boolean,
    telemetryService: InternalTelemetryService,
    errorHandler: ErrorHandler,
): StateReplay = StateEventReplay(
    worker = worker,
    loggerSupplier = loggerSupplier,
    clock = clock,
    processIdentifier = processIdentifier,
    showAllValues = showAllValues,
    telemetryService = telemetryService,
    errorHandler = errorHandler,
)
