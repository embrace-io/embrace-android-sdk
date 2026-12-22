package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.config.instrumented.OtelLimitsConfigImpl
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.utils.EmbTrace
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Checks whether the target thread is still responding by using the following strategy:
 *
 *  1. Creating a [android.os.Handler], on the target thread, and an executor on a monitor thread
 *  2. Using the 'monitoring' thread to message the target thread with a heartbeat
 *  3. Determining whether the target thread responds in time and taking stacktrace samples if not
 */
internal class ThreadBlockageServiceImpl(
    args: InstrumentationArgs,
    private val blockedThreadDetector: BlockedThreadDetector,
    private val watchdogWorker: BackgroundWorker,
    private val stacktraceSampler: ThreadBlockageSampler,
    random: Random = Random.Default,
    private val spanCache: ThreadBlockageSpanCache = ThreadBlockageSpanCache(args.clock, random),
) : ThreadBlockageService {

    private val clock = args.clock
    private val appStateTracker = args.processStateTracker
    private val telemetryDestination = args.destination
    private val configService = args.configService
    private val errorHandler = args.errorHandler
    private var delayedBackgroundCheckTask: ScheduledFuture<*>? = null

    /**
     * Schedules a delayed check that stops monitoring if the process started in the background and stays there. Must be called once,
     * straight after construction.
     */
    fun scheduleStartupBackgroundCheck() {
        if (appStateTracker.getAppState() == ProcessState.Background) {
            scheduleDelayedBackgroundCheck()
        }
    }

    override fun startCapture() {
        blockedThreadDetector.start()
    }

    override fun close() {
        cancelDelayedBackgroundCheck()
        blockedThreadDetector.close()
    }

    override fun simulateTargetThreadResponse() {
        blockedThreadDetector.onTargetThreadProcessedMessage(clock.now())
    }

    override fun handleCrash(crashId: String) {
        blockedThreadDetector.stop()
    }

    override fun onPostSessionChange() {
        spanCache.clear(stacktraceSampler::onPostSessionChange)
    }

    /**
     * When app goes to foreground, we need to monitor the target thread again to
     * capture stacktrace samples.
     */
    override fun onForeground() {
        // Cancel any pending delayed background check since we're now in foreground
        cancelDelayedBackgroundCheck()
        blockedThreadDetector.start()
    }

    /**
     * When app goes to background, we stop monitoring the target thread
     * because we don't need to sample stacktraces on background and we don't
     * want to affect customer's app performance.
     */
    override fun onBackground() {
        blockedThreadDetector.stop()
    }

    /**
     * Maps the sampler's intervals into the span cache as soon as one completes. This runs on the watchdog
     * thread, so [record] at session-part end (often on the main thread) only has to map an in-progress interval.
     */
    fun onIntervalCompleted() {
        spanCache.map(stacktraceSampler::getThreadBlockageIntervals)
    }

    override fun snapshotSpans(): List<Span> = EmbTrace.trace("anr-snapshot") {
        val spans = spanCache.map(stacktraceSampler::getThreadBlockageIntervals).map { it.second }
        if (configService.isOnlyUsingOtelExporters()) {
            spans
        } else {
            spans.map { span ->
                // where a stack trace cannot be capped, the span goes without its stack traces
                errorHandler.guardSdkCode(SdkErrorType.DataSourceDataCaptureFail, null) {
                    span.withStacktracesCapped(OtelLimitsConfigImpl.getMaxStacktraceLength())
                } ?: span.withoutStacktraces()
            }
        }
    }

    override fun record() = EmbTrace.trace("anr-record") {
        spanCache.map(stacktraceSampler::getThreadBlockageIntervals).forEach { (interval, span) ->
            telemetryDestination.recordCompletedSpan(
                name = "thread-blockage",
                startTimeMs = interval.startTime,
                endTimeMs = interval.endTime ?: clock.now(),
                type = EmbType.Performance.ThreadBlockage,
                attributes = span.attributes?.toEmbracePayload() ?: emptyMap(),
                events = span.events?.map { it.toArchSpanEvent() } ?: emptyList(),
            )
        }
    }

    /**
     * Schedules a delayed check to stop stacktrace sampling if the app is still in background.
     * This handles slow app startup scenarios where the app takes time to transition to foreground.
     */
    private fun scheduleDelayedBackgroundCheck() {
        delayedBackgroundCheckTask = watchdogWorker.schedule<Unit>(::stopMonitoringIfStillInBackground, 10, TimeUnit.SECONDS)
    }

    /**
     * Cancels the delayed background check task if it exists.
     */
    private fun cancelDelayedBackgroundCheck() {
        delayedBackgroundCheckTask?.cancel(false)
        delayedBackgroundCheckTask = null
    }

    /**
     * Stops stacktrace sampling monitoring if the app is currently in background state.
     * Called after a 10-second delay to handle slow startup scenarios.
     */
    private fun stopMonitoringIfStillInBackground() {
        if (appStateTracker.getAppState() == ProcessState.Background) {
            blockedThreadDetector.stop()
        }
        delayedBackgroundCheckTask = null
    }
}
