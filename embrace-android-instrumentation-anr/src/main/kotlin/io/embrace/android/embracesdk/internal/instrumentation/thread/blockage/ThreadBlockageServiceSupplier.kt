package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import android.os.Looper
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.worker.Worker

fun createThreadBlockageService(args: InstrumentationArgs): ThreadBlockageService? {
    val configService = args.configService
    if (!configService.config.autoDataCapture.threadBlockageCaptureEnabled ||
        !configService.config.threadBlockage.captureEnabled
    ) {
        return null
    }

    val watchdogWorker = args.backgroundWorker(Worker.Background.ThreadBlockageWatchdogWorker)
    val looper = Looper.getMainLooper()

    val cfg = configService.config.threadBlockage
    val stacktraceSampler = LiveThreadBlockageSampler(
        clock = args.clock,
        destination = args.destination,
        targetThread = looper.thread,
        maxIntervalsPerSession = cfg.maxIntervalsPerSession,
        maxSamplesPerInterval = cfg.maxStacktracesPerInterval,
        stacktraceFrameLimit = cfg.stacktraceFrameLimit,
    )
    val blockedThreadDetector = BlockedThreadDetector(
        watchdogWorker = watchdogWorker,
        clock = args.clock,
        looper = looper,
        errorHandler = args.errorHandler,
        intervalMs = cfg.sampleIntervalMs,
        blockedDurationThreshold = cfg.minDurationMs,
        listener = stacktraceSampler,
    )
    val service = ThreadBlockageServiceImpl(
        args = args,
        blockedThreadDetector = blockedThreadDetector,
        watchdogWorker = watchdogWorker,
        stacktraceSampler = stacktraceSampler,
    )
    service.scheduleStartupBackgroundCheck()
    return service
}
