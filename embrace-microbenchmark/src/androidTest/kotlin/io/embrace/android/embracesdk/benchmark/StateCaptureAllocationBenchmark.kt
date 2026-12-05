package io.embrace.android.embracesdk.benchmark

import android.app.Application
import android.os.Bundle
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.SessionPartChangeListener
import io.embrace.android.embracesdk.internal.arch.SessionPartEndListener
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.arch.destination.TelemetryDestinationImpl
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationTrackingInitListener
import io.embrace.android.embracesdk.internal.arch.navigation.NavigationTrackingService
import io.embrace.android.embracesdk.internal.arch.navigation.ScreenAttributesSource
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType
import io.embrace.android.embracesdk.internal.arch.schema.TelemetryAttributes
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateListener
import io.embrace.android.embracesdk.internal.arch.state.ProcessStateTracker
import io.embrace.android.embracesdk.internal.arch.store.DeliveredAeiStore
import io.embrace.android.embracesdk.internal.arch.store.NetworkCaptureRuleStore
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.config.BuildInfo
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.config.behavior.BehaviorThresholdCheck
import io.embrace.android.embracesdk.internal.config.behavior.NetworkBehaviorImpl
import io.embrace.android.embracesdk.internal.config.behavior.NetworkSpanForwardingBehaviorImpl
import io.embrace.android.embracesdk.internal.config.behavior.OtelBehaviorImpl
import io.embrace.android.embracesdk.internal.config.behavior.SensitiveKeysBehavior
import io.embrace.android.embracesdk.internal.config.behavior.TraceparentInjectionBehaviorImpl
import io.embrace.android.embracesdk.internal.config.behavior.UserSessionBehaviorImpl
import io.embrace.android.embracesdk.internal.config.instrumented.InstrumentedConfigImpl
import io.embrace.android.embracesdk.internal.config.remote.OtelKotlinSdkConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.resolved.AutoDataCaptureConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.injection.createCurrentSessionPartSpan
import io.embrace.android.embracesdk.internal.injection.createOtelSdkConfig
import io.embrace.android.embracesdk.internal.injection.createRedactionFunction
import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.ErrorHandlerImpl
import io.embrace.android.embracesdk.internal.logging.androidLogcat
import io.embrace.android.embracesdk.internal.network.http.HttpRequestInfoModifierChain
import io.embrace.android.embracesdk.internal.network.parent.NetworkSpanParents
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.impl.EmbClock
import io.embrace.android.embracesdk.internal.otel.logs.LogSinkImpl
import io.embrace.android.embracesdk.internal.otel.sdk.DataValidator
import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkWrapper
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanFactoryImpl
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.otel.spans.SpanService
import io.embrace.android.embracesdk.internal.otel.spans.SpanServiceImpl
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import io.embrace.android.embracesdk.internal.session.id.SessionIdsSnapshot
import io.embrace.android.embracesdk.internal.session.persistence.CompletedSpansWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionMetadataWriter
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartWriteTarget
import io.embrace.android.embracesdk.internal.session.persistence.SessionReconstructionService
import io.embrace.android.embracesdk.internal.session.persistence.SpanSnapshotsWriter
import io.embrace.android.embracesdk.internal.session.persistence.StateChangeLogSpanBuilder
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalReadResult
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalWriter
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.journal.JournalChangeData
import io.embrace.android.embracesdk.internal.state.journal.JournalCloseData
import io.embrace.android.embracesdk.internal.state.journal.JournalOpenData
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.storage.SdkStorage
import io.embrace.android.embracesdk.internal.store.Ordinal
import io.embrace.android.embracesdk.internal.store.OrdinalStore
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import io.embrace.android.embracesdk.internal.utils.BuildVersionChecker
import io.embrace.android.embracesdk.internal.utils.UuidSourceImpl
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import io.embrace.android.embracesdk.internal.worker.PriorityWorker
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.network.NetworkSpanParent
import io.embrace.android.embracesdk.network.http.HttpRequestInfo
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Measures thread-local allocation counts and allocated bytes on ART (release build) for state
 * capture v2 alongside v1 at 3 and 10 states. Counts are read from [Debug.getThreadAllocCount]
 * around the measured operations themselves, never timing and never whole-process counters.
 */
@Suppress("DEPRECATION")
@RunWith(AndroidJUnit4::class)
class StateCaptureAllocationBenchmark {

    private lateinit var workDir: File

    @Volatile
    private var blackhole: Any? = null

    @Before
    fun setup() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        workDir = File(ctx.cacheDir, "state_v2_alloc_bench_${System.nanoTime()}").apply { mkdirs() }
    }

    @Test
    fun runAllAllocationBenchmarks() {
        val lines = mutableListOf<String>()

        // Sanity check: thread-local counter counts only this thread's allocations even when another thread allocates.
        val stopNoise = AtomicBoolean(false)
        val noiseThread = Thread {
            while (!stopNoise.get()) {
                blackhole = ByteArray(128)
            }
        }.apply { start() }
        try {
            val sanity = measureTwoRuns("sanity_10_byte_arrays", iterations = 100) {
                repeat(10) { i ->
                    val arr = ByteArray(64)
                    arr[0] = i.toByte()
                    blackhole = arr
                }
            }
            lines.add(sanity.format())
            Log.i(TAG, "SANITY=${sanity.format()}")
            assertTrue(
                "Expected thread-local alloc counter to measure ~10 allocs/op, got ${sanity.run1Allocs}",
                sanity.run1Allocs in 8.0..15.0,
            )
        } finally {
            stopNoise.set(true)
            noiseThread.join(2000L)
        }

        for (stateCount in listOf(3, 10)) {
            measureReportChangeCheckpoints(stateCount, lines)
            measurePersistChangeCheckpoints(stateCount, lines)
            measurePartChange(stateCount, changesPerState = 0, label = "part_change_idle", lines = lines)
            measurePartChange(stateCount, changesPerState = 5, label = "part_change_5_each", lines = lines)
            measureReportWithWorkerHeldAndFree(stateCount, lines)
            measureLogStamping(stateCount, lines)
            measureReadPartForDelivery(stateCount, lines)
        }

        val summary = lines.joinToString("\n")
        Log.i(TAG, "=== ALLOCATION BENCHMARK RESULTS ===\n$summary\n=== END ===")
        val outFile = File(workDir.parentFile, "state_v2_alloc_results.txt")
        outFile.writeText(summary)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("results", summary) })
    }

    private fun measureReportChangeCheckpoints(stateCount: Int, lines: MutableList<String>) {
        val checkpoints = listOf(50, 500, 1500, 5000)

        // v2: StateDataSource -> EventBus -> StateRecorder -> StateJournalWriter (held worker so we measure reporting thread only)
        val envV2 = BenchEnv(workDir, stateCount, v2Enabled = true, holdJournalWorker = true)
        var counterV2 = 0
        for (target in checkpoints) {
            while (counterV2 < target) {
                counterV2++
                envV2.reportChange(counterV2 % stateCount, "pre-$counterV2")
            }
            val result = measureTwoRuns("v2_report_after_${target}_${stateCount}states", iterations = 100) {
                counterV2++
                envV2.reportChange(counterV2 % stateCount, "m-$counterV2")
            }
            lines.add(result.format())
        }
        envV2.close()

        // v1: StateDataSource -> SessionPartStateToken.update
        val envV1 = BenchEnv(workDir, stateCount, v2Enabled = false, holdJournalWorker = true)
        var counterV1 = 0
        for (target in checkpoints) {
            while (counterV1 < target) {
                counterV1++
                envV1.reportChange(counterV1 % stateCount, "pre-$counterV1")
            }
            val result = measureTwoRuns("v1_report_after_${target}_${stateCount}states", iterations = 100) {
                counterV1++
                envV1.reportChange(counterV1 % stateCount, "m-$counterV1")
            }
            lines.add(result.format())
        }
        envV1.close()
    }

    private fun measurePersistChangeCheckpoints(stateCount: Int, lines: MutableList<String>) {
        val checkpoints = listOf(50, 500, 1500, 5000)
        val names = stateNames(stateCount)

        // v2: direct single-record journal append on disk after N changes
        val v2Sessions = File(workDir, "persist_v2_$stateCount").apply { mkdirs() }
        val dir = SessionPartDirectory(1_700_000_000_000L, "11111111111111111111111111111111", "usid", PART_ID)
        File(v2Sessions, dir.dirName).mkdirs()
        val clock = MutableClock(1_700_000_000_000L)
        val target = SessionPartWriteTarget(lazy { v2Sessions }, clock) { dir }
        val writer = StateJournalWriter(target, inlineWorker(), benchErrorHandler(clock), NoopTelemetry)
        writer.enqueueOpen(JournalOpenData("proc", 0L, clock.now(), names.map { StateEntry(it, "init", false) }, emptyMap()))
        var seq = 0L
        for (cp in checkpoints) {
            while (seq < cp) {
                seq++
                writer.enqueueChange(JournalChangeData(seq, clock.now() + seq, names[(seq.toInt() - 1) % stateCount], "v-${seq % 10}", false, emptyMap()))
            }
            val res = measureTwoRuns("v2_persist_after_${cp}_${stateCount}states", iterations = 50) {
                seq++
                writer.enqueueChange(JournalChangeData(seq, clock.now() + seq, names[(seq.toInt() - 1) % stateCount], "m-${seq % 10}", false, emptyMap()))
            }
            lines.add(res.format())
        }
        writer.closeFile()

        // v1: SpanSnapshotsWriter rewriting a live state span holding N transition events
        for (cp in checkpoints) {
            val v1Sessions = File(workDir, "persist_v1_${stateCount}_$cp").apply { mkdirs() }
            File(v1Sessions, dir.dirName).mkdirs()
            val v1Target = SessionPartWriteTarget(lazy { v1Sessions }, clock) { dir }
            val events = (1..cp).map { idx ->
                SpanEvent(
                    name = "transition",
                    timestampNanos = (clock.now() + idx).millisToNanos(),
                    attributes = listOf(Attribute("emb.state.new_value", "v-${idx % 10}")),
                )
            }
            val span = Span(
                traceId = "11111111111111111111111111111111",
                spanId = "2222222222222222",
                parentSpanId = "0000000000000000",
                name = "emb-state-screen-automatic",
                startTimeNanos = clock.now().millisToNanos(),
                events = events,
                attributes = listOf(Attribute(EmbType.State.key, EmbType.State.value), Attribute("emb.state.initial_value", "init")),
                links = emptyList(),
            )
            val snapWriter = SpanSnapshotsWriter(v1Target, benchErrorHandler(clock))
            val iters = if (cp >= 1500) 5 else 20
            val res = measureTwoRuns("v1_persist_after_${cp}_${stateCount}states", iterations = iters) {
                snapWriter.write(listOf(span))
            }
            snapWriter.close()
            lines.add(res.format())
        }
    }

    private fun measurePartChange(stateCount: Int, changesPerState: Int, label: String, lines: MutableList<String>) {
        // v2 part change: rotateJournal on StateRecorder
        val envV2 = BenchEnv(workDir, stateCount, v2Enabled = true, holdJournalWorker = true)
        var seqV2 = 0
        val resV2 = measureTwoRuns("v2_${label}_${stateCount}states", iterations = 40) {
            if (changesPerState > 0) {
                repeat(changesPerState) {
                    for (s in 0 until stateCount) {
                        seqV2++
                        envV2.reportChange(s, "p-$seqV2")
                    }
                }
            }
            envV2.rotatePart()
        }
        envV2.close()
        lines.add(resV2.format())

        // v1 part change: end & start all N state spans
        val envV1 = BenchEnv(workDir, stateCount, v2Enabled = false, holdJournalWorker = true)
        var seqV1 = 0
        val resV1 = measureTwoRuns("v1_${label}_${stateCount}states", iterations = 40) {
            if (changesPerState > 0) {
                repeat(changesPerState) {
                    for (s in 0 until stateCount) {
                        seqV1++
                        envV1.reportChange(s, "p-$seqV1")
                    }
                }
            }
            envV1.rotatePart()
        }
        envV1.close()
        lines.add(resV1.format())
    }

    private fun measureReportWithWorkerHeldAndFree(stateCount: Int, lines: MutableList<String>) {
        // Worker held (never runs during measurement)
        val envHeld = BenchEnv(workDir, stateCount, v2Enabled = true, holdJournalWorker = true)
        var c1 = 0
        val resHeld = measureTwoRuns("v2_report_worker_held_${stateCount}states", iterations = 100) {
            c1++
            envHeld.reportChange(c1 % stateCount, "h-$c1")
        }
        envHeld.close()
        lines.add(resHeld.format())

        // Worker idle and free to run on a real single background thread
        val realExec = Executors.newSingleThreadScheduledExecutor()
        val envFree = BenchEnv(workDir, stateCount, v2Enabled = true, holdJournalWorker = false, realExecutor = realExec)
        var c2 = 0
        val resFree = measureTwoRuns("v2_report_worker_free_${stateCount}states", iterations = 100) {
            c2++
            envFree.reportChange(c2 % stateCount, "f-$c2")
            // Let the background worker finish so it is idle before the next report
            val latch = CountDownLatch(1)
            realExec.execute { latch.countDown() }
            latch.await(1, TimeUnit.SECONDS)
        }
        envFree.close()
        realExec.shutdownNow()
        lines.add(resFree.format())
    }

    private fun measureLogStamping(stateCount: Int, lines: MutableList<String>) {
        // v2 Embrace-only (packed, no customer log receivers)
        val envV2Embrace = BenchEnv(workDir, stateCount, v2Enabled = true, holdJournalWorker = true, addCustomerLogExporter = false)
        envV2Embrace.reportChange(0, "warm")
        envV2Embrace.emitLog("warm") // prime packed cache
        val resV2NoChange = measureTwoRuns("v2_log_embrace_no_change_${stateCount}states", iterations = 100) {
            envV2Embrace.emitLog("steady")
        }
        lines.add(resV2NoChange.format())

        var changeIdx = 0
        val resV2FirstAfter = measureTwoRuns("v2_log_embrace_first_after_change_${stateCount}states", iterations = 100) {
            changeIdx++
            envV2Embrace.reportChange(0, "c-$changeIdx")
            envV2Embrace.emitLog("first")
        }
        lines.add(resV2FirstAfter.format())
        envV2Embrace.close()

        // v2 with customer log exporter (packed + plain form)
        val envV2Customer = BenchEnv(workDir, stateCount, v2Enabled = true, holdJournalWorker = true, addCustomerLogExporter = true)
        envV2Customer.reportChange(0, "warm")
        envV2Customer.emitLog("warm")
        val resV2CustNoChange = measureTwoRuns("v2_log_customer_no_change_${stateCount}states", iterations = 100) {
            envV2Customer.emitLog("steady")
        }
        lines.add(resV2CustNoChange.format())

        var changeIdxC = 0
        val resV2CustFirstAfter = measureTwoRuns("v2_log_customer_first_after_change_${stateCount}states", iterations = 100) {
            changeIdxC++
            envV2Customer.reportChange(0, "cc-$changeIdxC")
            envV2Customer.emitLog("first")
        }
        lines.add(resV2CustFirstAfter.format())
        envV2Customer.close()

        // v1 log stamping (no change & first after change)
        val envV1 = BenchEnv(workDir, stateCount, v2Enabled = false, holdJournalWorker = true, addCustomerLogExporter = false)
        envV1.reportChange(0, "warm")
        envV1.emitLog("warm")
        val resV1NoChange = measureTwoRuns("v1_log_no_change_${stateCount}states", iterations = 100) {
            envV1.emitLog("steady")
        }
        lines.add(resV1NoChange.format())

        var changeIdxV1 = 0
        val resV1FirstAfter = measureTwoRuns("v1_log_first_after_change_${stateCount}states", iterations = 100) {
            changeIdxV1++
            envV1.reportChange(0, "v1c-$changeIdxV1")
            envV1.emitLog("first")
        }
        lines.add(resV1FirstAfter.format())
        envV1.close()
    }

    private fun measureReadPartForDelivery(stateCount: Int, lines: MutableList<String>) {
        val names = stateNames(stateCount)
        val clock = MutableClock(1_700_000_000_000L)
        val dir = SessionPartDirectory(clock.now(), "11111111111111111111111111111111", "usid", PART_ID)
        val sessionSpan = Span(
            traceId = "11111111111111111111111111111111",
            spanId = "2222222222222222",
            parentSpanId = "0000000000000000",
            name = "emb-session",
            startTimeNanos = clock.now().millisToNanos(),
            endTimeNanos = (clock.now() + 60_000L).millisToNanos(),
            attributes = listOf(
                Attribute("emb.type", "ux.session"),
                Attribute("emb.process_identifier", "proc-bench"),
                Attribute("emb.session_part_id", PART_ID),
                Attribute("emb.user_session_id", "usid"),
            ),
        )

        // Prepare v2 part on disk (metadata + session span + state_journal.pb with 50 changes)
        val v2Root = File(workDir, "read_v2_$stateCount").apply { mkdirs() }
        val v2Part = File(v2Root, dir.dirName).apply { mkdirs() }
        val v2Target = SessionPartWriteTarget(lazy { v2Root }, clock) { dir }
        val err = benchErrorHandler(clock)
        SessionMetadataWriter(v2Target, { EnvelopeMetadata() }, { EnvelopeResource() }, "0.1.0", "session", { null }, err).write()
        CompletedSpansWriter(v2Target, err).apply {
            write(listOf(sessionSpan))
            close()
        }
        val jw = StateJournalWriter(v2Target, inlineWorker(), err, NoopTelemetry)
        jw.enqueueOpen(JournalOpenData("proc-bench", 0L, clock.now(), names.map { StateEntry(it, "init", false) }, emptyMap()))
        for (i in 1..50) {
            jw.enqueueChange(JournalChangeData(i.toLong(), clock.now() + i, names[(i - 1) % stateCount], "v-$i", false, emptyMap()))
        }
        jw.enqueueClose(JournalCloseData(50L, 0, null, emptyList()))
        jw.closeFile()

        val v2Recon = SessionReconstructionService(lazy { v2Root }, err)
        val resV2 = measureTwoRuns("v2_read_part_50changes_${stateCount}states", iterations = 40) {
            val part = checkNotNull(v2Recon.reconstruct(dir))
            val j = (v2Recon.readStateJournal(dir) as StateJournalReadResult.Read).journal
            StateChangeLogSpanBuilder.build(j, part.envelope.data.spans!!.first())
        }
        lines.add(resV2.format())

        // Prepare v1 part on disk (metadata + session span + N state spans holding 50 changes total)
        val v1Root = File(workDir, "read_v1_$stateCount").apply { mkdirs() }
        File(v1Root, dir.dirName).mkdirs()
        val v1Target = SessionPartWriteTarget(lazy { v1Root }, clock) { dir }
        SessionMetadataWriter(v1Target, { EnvelopeMetadata() }, { EnvelopeResource() }, "0.1.0", "session", { null }, err).write()
        val perStateEvents = names.mapIndexed { idx, name ->
            val evs = (1..50).filter { (it - 1) % stateCount == idx }.map { i ->
                SpanEvent("transition", (clock.now() + i).millisToNanos(), listOf(Attribute("emb.state.new_value", "v-$i")))
            }
            Span(
                traceId = "1111111111111111111111111111111$idx".take(32),
                spanId = "333333333333333$idx".take(16),
                parentSpanId = "0000000000000000",
                name = "emb-state-$name",
                startTimeNanos = clock.now().millisToNanos(),
                endTimeNanos = (clock.now() + 60_000L).millisToNanos(),
                events = evs,
                attributes = listOf(Attribute(EmbType.State.key, EmbType.State.value), Attribute("emb.state.initial_value", "init")),
                links = emptyList(),
            )
        }
        CompletedSpansWriter(v1Target, err).apply {
            write(listOf(sessionSpan) + perStateEvents)
            close()
        }
        val v1Recon = SessionReconstructionService(lazy { v1Root }, err)
        val resV1 = measureTwoRuns("v1_read_part_50changes_${stateCount}states", iterations = 40) {
            checkNotNull(v1Recon.reconstruct(dir))
        }
        lines.add(resV1.format())
    }

    private data class TwoRunMeasurement(
        val name: String,
        val run1Allocs: Double,
        val run2Allocs: Double,
        val run1Bytes: Double,
        val run2Bytes: Double,
    ) {
        fun format(): String = String.format(
            "%-48s run1_allocs=%7.2f run2_allocs=%7.2f diff=%5.2f | run1_bytes=%9.1f run2_bytes=%9.1f",
            name,
            run1Allocs,
            run2Allocs,
            kotlin.math.abs(run1Allocs - run2Allocs),
            run1Bytes,
            run2Bytes,
        )
    }

    private inline fun measureTwoRuns(
        name: String,
        iterations: Int,
        crossinline block: () -> Unit,
    ): TwoRunMeasurement {
        // Warmup so JIT and lazy state settle before counting
        repeat(minOf(20, iterations)) { block() }
        val (a1, b1) = measureOnce(iterations, block)
        val (a2, b2) = measureOnce(iterations, block)
        return TwoRunMeasurement(name, a1, a2, b1, b2)
    }

    private inline fun measureOnce(
        iterations: Int,
        crossinline block: () -> Unit,
    ): Pair<Double, Double> {
        Debug.startAllocCounting()
        try {
            val startCount = Debug.getThreadAllocCount()
            val startSize = Debug.getThreadAllocSize()
            for (i in 0 until iterations) {
                block()
            }
            val endCount = Debug.getThreadAllocCount()
            val endSize = Debug.getThreadAllocSize()
            val allocs = endCount - startCount
            val bytes = endSize - startSize
            return (allocs.toDouble() / iterations) to (bytes.toDouble() / iterations)
        } finally {
            Debug.stopAllocCounting()
        }
    }

    private class BenchEnv(
        parentDir: File,
        stateCount: Int,
        private val v2Enabled: Boolean,
        holdJournalWorker: Boolean,
        realExecutor: ScheduledExecutorService? = null,
        addCustomerLogExporter: Boolean = false,
    ) {
        private val sessionsDir = File(parentDir, "env_${if (v2Enabled) "v2" else "v1"}_${stateCount}_${System.nanoTime()}").apply { mkdirs() }
        private val clock = MutableClock(1_700_000_000_000L)
        private val errorHandler = benchErrorHandler(clock)
        private val eventBus = EventBus(errorHandler)
        private val uuidSource = UuidSourceImpl()
        private val remote = RemoteConfig(
            otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 100f),
            pctStateCaptureEnabledV2 = 100f,
            pctStateV2Enabled = if (v2Enabled) 100f else 0f,
            pctMultiFilePersistenceEnabled = 100f,
        )
        private val configService = BenchConfigService(remote, v2Enabled)
        private val spanRepository = SpanRepository(errorHandler)
        private val logSink = LogSinkImpl(errorHandler)
        private val openTelemetryClock = EmbClock(clock)
        private val externalOtelConfig = ExternalOtelConfig().apply {
            if (addCustomerLogExporter) {
                addLogExporter(
                    object : LogRecordExporter {
                        override suspend fun export(telemetry: List<LogRecordData>) = OperationResultCode.Success
                        override suspend fun forceFlush() = OperationResultCode.Success
                        override suspend fun shutdown() = OperationResultCode.Success
                    },
                )
            }
        }
        private val recorder: StateRecorder? = if (v2Enabled) {
            StateRecorder(
                clock = clock,
                processIdentifierProvider = { "proc-bench" },
                telemetryService = NoopTelemetry,
                errorHandler = errorHandler,
            ).also { it.subscribe(eventBus) }
        } else {
            null
        }
        private val dataSources = mutableListOf<BenchStateDataSource>()
        private val otelSdkConfig = createOtelSdkConfig(
            spanRepository = spanRepository,
            logSink = logSink,
            instrumentedConfig = InstrumentedConfigImpl,
            systemInfo = SystemInfo(),
            uuidSource = uuidSource,
            errorHandler = errorHandler,
            externalOtelConfig = externalOtelConfig,
            eventMetadataProvider = {
                if (v2Enabled) {
                    emptyMap()
                } else {
                    buildMap {
                        for (ds in dataSources) {
                            if (ds.isActive()) {
                                ds.currentStateAttributes().forEach { (k, v) -> put(k, v.toString()) }
                            }
                        }
                    }
                }
            },
            clock = clock,
            stateSnapshotReader = recorder,
        )
        private lateinit var spanService: SpanService
        private val otelSdkWrapper = OtelSdkWrapper(
            otelClock = openTelemetryClock,
            configuration = otelSdkConfig,
            spanServiceProvider = { spanService },
            errorHandler = errorHandler,
            useKotlinSdk = true,
        )
        private val dataValidator = DataValidator(telemetryService = NoopTelemetry)
        private val currentSessionPartSpan: io.embrace.android.embracesdk.internal.spans.CurrentSessionPartSpan =
            createCurrentSessionPartSpan(
            openTelemetryClock = openTelemetryClock,
            telemetryService = NoopTelemetry,
            errorHandler = errorHandler,
            spanRepository = spanRepository,
            tracerSupplier = { otelSdkWrapper.sdkTracer },
            openTelemetrySupplier = { otelSdkWrapper.openTelemetryKotlin },
            embraceSpanFactorySupplier = { embraceSpanFactory },
            uuidSource = uuidSource,
            otelBehaviorSupplier = { configService.otelBehavior },
            customBreadcrumbLimitSupplier = { 100 },
        )
        private val embraceSpanFactory = EmbraceSpanFactoryImpl(
            openTelemetryClock = openTelemetryClock,
            spanRepository = spanRepository,
            dataValidator = dataValidator,
            stopCallback = currentSessionPartSpan::spanStopCallback,
            redactionFunction = createRedactionFunction(SensitiveKeysBehavior(configService.config.sensitiveKeys)),
            telemetryService = NoopTelemetry,
            errorHandler = errorHandler,
            stateSnapshotReader = recorder,
        )
        private val destination: TelemetryDestination
        private val journalWorker: BackgroundWorker = when {
            realExecutor != null -> BackgroundWorker(realExecutor)
            holdJournalWorker -> heldWorker()
            else -> inlineWorker()
        }
        private var partIdx = 0
        private var currentWriter: StateJournalWriter? = null

        init {
            spanService = SpanServiceImpl(
                spanRepository = spanRepository,
                canStartNewSpan = { _, _, _ -> true },
                dataValidator = dataValidator,
                embraceSpanFactory = embraceSpanFactory,
                tracer = otelSdkWrapper.sdkTracer,
                openTelemetry = otelSdkWrapper.openTelemetryKotlin,
            )
            currentSessionPartSpan.initializeService(clock.now())
            destination = TelemetryDestinationImpl(
                clock = clock,
                spanService = spanService,
                loggerSupplier = { otelSdkWrapper.sdkLogger },
                currentSessionPartSpan = currentSessionPartSpan,
            )

            val args = BenchInstrumentationArgs(configService, destination, errorHandler, clock, eventBus, sessionsDir)
            for (name in stateNames(stateCount)) {
                val ds = BenchStateDataSource(args, name, maxTransitions = 10_000)
                ds.onDataCaptureEnabled()
                dataSources.add(ds)
            }
            openNewPart()
        }

        private fun openNewPart() {
            partIdx++
            if (v2Enabled) {
                val dir = SessionPartDirectory(clock.now(), "uuid-$partIdx", "usid", "part-$partIdx")
                File(sessionsDir, dir.dirName).mkdirs()
                val target = SessionPartWriteTarget(lazy { sessionsDir }, clock) { dir }
                val next = StateJournalWriter(target, journalWorker, errorHandler, NoopTelemetry)
                val prev = currentWriter
                currentWriter = next
                if (prev == null) {
                    recorder?.openJournal(next, clock.now())
                } else {
                    recorder?.rotateJournal(next, clock.now())
                    prev.closeFile()
                }
            } else {
                dataSources.forEach { it.onPreSessionEnd() }
                dataSources.forEach { it.onPostSessionChange() }
            }
        }

        fun rotatePart() {
            clock.tick(10L)
            openNewPart()
        }

        fun reportChange(stateIndex: Int, value: String) {
            clock.tick(1L)
            dataSources[stateIndex].onStateChange(value, clock.now())
        }

        fun emitLog(message: String) {
            destination.addLog(SchemaType.Log(TelemetryAttributes()), LogSeverity.INFO, message)
            logSink.flushBatch()
        }

        fun close() {
            currentWriter?.closeFile()
            otelSdkConfig.close()
        }
    }

    private class BenchState(value: String, name: String) : SchemaType.State<String>(value, name)

    private class BenchStateDataSource(
        args: InstrumentationArgs,
        name: String,
        maxTransitions: Int,
    ) : StateDataSource<String>(
        args = args,
        stateTypeFactory = { BenchState(it, name) },
        defaultValue = "init",
        maxTransitions = maxTransitions,
    )

    private class MutableClock(private var currentMs: Long) : Clock {
        override fun now(): Long = currentMs
        fun tick(ms: Long) {
            currentMs += ms
        }
    }

    private class BenchConfigService(
        remoteConfig: RemoteConfig,
        override val isStateV2Active: Boolean,
    ) : ConfigService {
        private val thresholdCheck = BehaviorThresholdCheck { "device-id" }
        override val config = EmbraceConfig(
            persistence = { PersistenceConfig(multiFileEnabled = { true }) },
            autoDataCapture = { AutoDataCaptureConfig(stateCaptureEnabled = { true }, stateV2Enabled = { isStateV2Active }) },
        )
        override val sessionBehavior = UserSessionBehaviorImpl(remoteConfig)
        override val networkBehavior = NetworkBehaviorImpl(InstrumentedConfigImpl, remoteConfig, 0L)
        override val traceparentInjectionBehavior = TraceparentInjectionBehaviorImpl(thresholdCheck, InstrumentedConfigImpl, remoteConfig)
        override val networkSpanForwardingBehavior =
            NetworkSpanForwardingBehaviorImpl(traceparentInjectionBehavior, thresholdCheck, InstrumentedConfigImpl, remoteConfig)
        override val otelBehavior = OtelBehaviorImpl(thresholdCheck, InstrumentedConfigImpl, remoteConfig)
        override val enabledPctRollouts: List<String> = emptyList()
        override val appFramework: AppFramework = AppFramework.NATIVE
        override val appId: String = "abcde"
        override val buildInfo = BuildInfo(null, null, null, null, "1.0", "1", "io.embrace.bench")
        override val deviceId: String = "bench-device"
        override val nativeSymbolMap: Map<String, String>? = null
        override fun isOnlyUsingOtelExporters(): Boolean = false
        override fun scheduleConfigRequests() {}
    }

    private class BenchInstrumentationArgs(
        override val configService: ConfigService,
        override val destination: TelemetryDestination,
        override val errorHandler: ErrorHandler,
        override val clock: Clock,
        override val eventBus: EventBus,
        private val rootDir: File,
    ) : InstrumentationArgs {
        override val processStartTimeMs: Long = clock.now()
        override val versionChecker = BuildVersionChecker
        override val systemInfo = SystemInfo()
        override val context = InstrumentationRegistry.getInstrumentation().targetContext
        override val application = context.applicationContext as Application
        override val processStateTracker = object : ProcessStateTracker {
            override fun getAppState(): ProcessState = ProcessState.FOREGROUND
            override fun addListener(listener: ProcessStateListener) {}
            override fun register() {}
            override fun close() {}
        }
        override val httpRequestInfoModifierChain = HttpRequestInfoModifierChain(errorHandler)
        override val networkSpanParents = object : NetworkSpanParents {
            override fun currentParent(): NetworkSpanParent? = null
            override fun appDecision(request: HttpRequestInfo): NetworkSpanParent = NetworkSpanParent.USE_DEFAULT
        }
        override val telemetryService: InternalTelemetryService = NoopTelemetry
        override val deliveredAeiStore = object : DeliveredAeiStore {
            override fun ids(): Set<String> = emptySet()
            override fun add(id: String) {}
            override fun retainOnly(activeIds: Set<String>) {}
        }
        override val networkCaptureRuleStore = object : NetworkCaptureRuleStore {
            override fun remaining(ruleId: String, default: Int): Int = default
            override fun decrement(ruleId: String, default: Int) {}
        }
        override val serializer = EmbraceSerializer()
        override val uuidSource = UuidSourceImpl()
        override val ordinalStore = object : OrdinalStore {
            override fun incrementAndGet(ordinal: Ordinal, scope: String?, seed: () -> Int): Int = 1
        }
        override val packageInfo = null
        override val processIdentifier: String = "proc-bench"
        override val crashMarkerFile = File(rootDir, "crash_marker")
        override val sdkStorage = object : SdkStorage {
            override val fileSystem: okio.FileSystem = okio.FileSystem.SYSTEM
            override fun dir(dir: SdkDir) = rootDir.toOkioPath()
            override fun path(dir: SdkDir) = rootDir.toOkioPath()
            override fun deleteTelemetry() {}
        }
        override val navigationTrackingService = object : NavigationTrackingService {
            override var navigationTrackingInitListener: NavigationTrackingInitListener =
                object : NavigationTrackingInitListener {
                    override fun trackNavigation(activity: android.app.Activity, controller: Any?) {}
                }

            override fun addScreenAttributesSource(source: ScreenAttributesSource) {}
            override fun collectScreenAttributes(sink: (key: String, value: String) -> Unit) {}
            override fun trackNavigation(activity: android.app.Activity, controller: Any?) {}
        }
        override fun backgroundWorker(worker: Worker.Background): BackgroundWorker = heldWorker()
        override fun <T> priorityWorker(worker: Worker.Priority): PriorityWorker<T> = error("unused")
        override fun <T> systemService(name: String): T? = null
        override fun sessionPartId(): String = PART_ID
        override fun userSessionId(): String = "usid"
        override fun activeSessionIds(): SessionIdsSnapshot = SessionIdsSnapshot("usid", PART_ID)
        override fun userSessionProperties(): Map<String, String> = emptyMap()
        override fun registerSessionPartChangeListener(listener: SessionPartChangeListener) {}
        override fun registerSessionPartEndListener(listener: SessionPartEndListener) {}
    }

    private object NoopTelemetry : InternalTelemetryService {
        override fun onPublicApiCalled(name: String) {}
        override fun logStorageTelemetry(storageTelemetry: Map<String, String>) {}
        override fun trackAppliedLimit(telemetryType: String, limitType: AppliedLimitType) {}
        override fun trackSlowCallback(name: String, durationMs: Long) {}
        override fun getAndClearTelemetryAttributes(): Map<String, String> = emptyMap()
    }

    private companion object {
        private const val TAG: String = "StateV2AllocBench"
        private const val PART_ID: String = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"

        private fun stateNames(count: Int): List<String> = when (count) {
            3 -> listOf("network", "power", "screen-automatic")
            else -> listOf("network", "power", "screen-automatic") + (4..count).map { "state-$it" }
        }

        private fun benchErrorHandler(clock: Clock): ErrorHandler = ErrorHandlerImpl(clock::now, ::androidLogcat)

        private fun inlineWorker(): BackgroundWorker {
            val delegate = Executors.newSingleThreadScheduledExecutor()
            val inline = object : ScheduledExecutorService by delegate {
                override fun submit(task: Runnable): Future<*> {
                    task.run()
                    return FutureTask(task, Unit).apply { run() }
                }
            }
            return BackgroundWorker(inline)
        }

        private fun heldWorker(): BackgroundWorker {
            val delegate = Executors.newSingleThreadScheduledExecutor()
            val held = object : ScheduledExecutorService by delegate {
                override fun submit(task: Runnable): Future<*> = FutureTask(task, Unit)
                override fun <T> submit(task: Callable<T>): Future<T> = FutureTask(task)
                override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
                    throw UnsupportedOperationException()
                override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> =
                    throw UnsupportedOperationException()
            }
            return BackgroundWorker(held)
        }
    }
}
