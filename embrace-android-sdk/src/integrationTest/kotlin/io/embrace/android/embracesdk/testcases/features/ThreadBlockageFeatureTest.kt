package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.assertions.assertMatches
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.PersistenceMode
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.ThreadBlockageRemoteConfig
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbAnrAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.LifecycleTrackerMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.opentelemetry.kotlin.semconv.ExceptionAttributes
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

private const val INTERVAL_MS = 100L
private const val THREAD_BLOCKAGE_THRESHOLD_MS = 1000L
private const val MAX_SAMPLE_COUNT = 80
private const val MAX_STACKTRACE_COUNT = 80
private const val MAX_FRAME_COUNT = 200
private const val MAX_INTERVAL_COUNT = 5
private const val SPAN_NAME = "emb-thread-blockage"

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class ThreadBlockageFeatureTest(
    private val persistenceMode: PersistenceMode,
    private val otelSdkMode: OtelSdkMode,
) {

    private lateinit var watchdogExecutor: BlockingScheduledExecutorService
    private var startTimeMs: Long = 0L

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode, persistenceMode, LifecycleTrackerMode.ANDROIDX) {
        EmbraceSetupInterface(
            workersToFake = listOf(Worker.Background.ThreadBlockageWatchdogWorker),
            threadBlockageWatchdogThread = Thread.currentThread()
        ).also {
            with(it) {
                watchdogExecutor = getFakedWorkerExecutor(Worker.Background.ThreadBlockageWatchdogWorker)
                watchdogExecutor.blockingMode = true
            }
        }
    }

    @Test
    fun `trigger thread blockage`() {
        val firstSampleCount = 20
        val secondSampleCount = 10
        var secondStartTime: Long? = null

        testRule.runTest(
            testCaseAction = {
                startTimeMs = recordSession {
                    triggerThreadBlockage(firstSampleCount)
                    secondStartTime = clock.now()
                    triggerThreadBlockage(secondSampleCount)
                }.actionTimeMs
            },
            assertAction = {
                val message = getSingleSessionEnvelope()

                // assert thread blockages received
                val spans = message.findThreadBlockageSpans()
                assertEquals(2, spans.size)
                assertThreadBlockageReceived(spans[0], startTimeMs, firstSampleCount)
                assertThreadBlockageReceived(spans[1], checkNotNull(secondStartTime), secondSampleCount)
            },
            otelExportAssertion = {
                awaitSpansWithType(2, EmbType.Performance.ThreadBlockage)
            }
        )
    }

    @Test
    fun `exceed max samples for one interval`() {
        val sampleCount = 100

        testRule.runTest(
            testCaseAction = {
                startTimeMs = recordSession {
                    triggerThreadBlockage(sampleCount)
                }.actionTimeMs
            },
            assertAction = {
                val message = getSingleSessionEnvelope()

                // assert thread blockages received
                val spans = message.findThreadBlockageSpans()
                val span = spans.single()
                assertThreadBlockageReceived(span, startTimeMs, sampleCount)
            }
        )
    }

    @Test
    fun `samples past the stacktrace limit are sent without a stacktrace`() {
        val configuredLimit = 100

        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(
                threadBlockageRemoteConfig = ThreadBlockageRemoteConfig(maxSamplesPerInterval = configuredLimit),
            ),
            testCaseAction = {
                startTimeMs = recordSession {
                    triggerThreadBlockage(configuredLimit + 20, onSample = ::takeSampleWithNewStacktrace)
                }.actionTimeMs
            },
            assertAction = {
                val span = getSingleSessionEnvelope().findThreadBlockageSpans().single()
                assertThreadBlockageReceived(
                    span = span,
                    startTime = startTimeMs,
                    sampleCount = configuredLimit + 20,
                    maxSampleCount = configuredLimit,
                )
                val hasStacktrace = checkNotNull(span.events).map { event ->
                    event.attributes?.findAttributeValue(ExceptionAttributes.EXCEPTION_STACKTRACE) != null
                }
                assertEquals(List(configuredLimit) { it < MAX_STACKTRACE_COUNT }, hasStacktrace)
            }
        )
    }

    @Test
    fun `exceed max intervals for one session`() {
        val initialSamples = 10
        val extraSamples = 5
        val intervalCount = 8
        val startTimes = mutableListOf<Long>()

        testRule.runTest(
            testCaseAction = {
                recordSession {
                    repeat(intervalCount) { index ->
                        startTimes.add(clock.now())
                        triggerThreadBlockage(initialSamples + (index * extraSamples))
                    }
                }
            },
            assertAction = {
                val message = getSingleSessionEnvelope()

                // assert thread blockages received
                val spans = message.findThreadBlockageSpans()
                assertEquals(intervalCount, spans.size)

                repeat(intervalCount) { index ->
                    val span = spans[index]
                    val expectedSamples = initialSamples + (index * extraSamples)

                    // older intervals get dropped because they have fewer samples.
                    val intervalCode = when {
                        index < intervalCount - MAX_INTERVAL_COUNT -> "1"
                        else -> "0"
                    }
                    assertThreadBlockageReceived(span, startTimes[index], expectedSamples, intervalCode)
                }
            }
        )
    }

    @Test
    fun `in progress thread blockage added to payload`() {
        val sampleCount = 20
        var endTime: Long = -1

        testRule.runTest(
            testCaseAction = {
                recordSession {
                    triggerThreadBlockage(sampleCount, incomplete = true)
                }.let {
                    startTimeMs = it.actionTimeMs
                    endTime = it.endTimeMs
                }
            },
            assertAction = {
                val message = getSingleSessionEnvelope()

                // assert thread blockages received
                val spans = message.findThreadBlockageSpans()
                val span = spans.single()
                assertThreadBlockageReceived(span, startTimeMs, sampleCount, endTime = endTime)
            }
        )
    }

    @Test
    fun `thread blockage with the most samples and frames keeps every stacktrace`() {
        testRule.runTest(
            testCaseAction = {
                recordSession {
                    triggerThreadBlockage(MAX_SAMPLE_COUNT, onSample = ::takeSampleWithNewStacktrace)
                }
            },
            assertAction = {
                val span = getSingleSessionEnvelope().findThreadBlockageSpans().single()
                val frameCounts = checkNotNull(span.events).map { event ->
                    event.attributes?.findAttributeValue(ExceptionAttributes.EXCEPTION_STACKTRACE)?.lines()?.size
                }
                assertEquals(List(MAX_SAMPLE_COUNT) { MAX_FRAME_COUNT }, frameCounts)
            }
        )
    }

    /**
     * A stacktrace that repeats the one before is left out of the payload, so this alternates between two.
     */
    private fun takeSampleWithNewStacktrace(index: Int, takeSample: () -> Unit) {
        when (index % 2) {
            0 -> even(MAX_FRAME_COUNT, takeSample)
            else -> odd(MAX_FRAME_COUNT, takeSample)
        }
    }

    /**
     * Runs [action] below [depth] more frames, as [odd] does. The two differ only in name, so that their stacktraces do too.
     * The names are short to keep the span under the size at which it is dropped.
     */
    private fun even(depth: Int, action: () -> Unit) {
        if (depth == 0) action() else even(depth - 1, action)
    }

    private fun odd(depth: Int, action: () -> Unit) {
        if (depth == 0) action() else odd(depth - 1, action)
    }

    private fun assertThreadBlockageReceived(
        span: Span,
        startTime: Long,
        sampleCount: Int,
        expectedIntervalCode: String = "0",
        maxSampleCount: Int = MAX_SAMPLE_COUNT,
        endTime: Long = startTime + THREAD_BLOCKAGE_THRESHOLD_MS + (sampleCount * INTERVAL_MS),
    ) {
        // assert span start/end times
        assertEquals(startTime, span.startTimeNanos?.nanosToMillis())
        assertEquals(endTime, span.endTimeNanos?.nanosToMillis())

        // assert span attributes
        span.attributes?.assertMatches(
            mapOf(
                "emb.type" to "perf.thread_blockage",
                EmbAnrAttributes.INTERVAL_CODE to expectedIntervalCode
            )
        )

        val events = checkNotNull(span.events)
        val expectedEventCount = when (expectedIntervalCode) {
            "1" -> 0
            else -> minOf(sampleCount, maxSampleCount)
        }
        assertEquals(expectedEventCount, events.size)

        events.forEachIndexed { index, event ->
            assertEquals("perf.thread_blockage_sample", event.name)

            // assert attributes
            event.attributes?.assertMatches(
                mapOf(
                    "emb.type" to "perf.thread_blockage_sample",
                    EmbAnrAttributes.SAMPLE_OVERHEAD to 0,
                    EmbAnrAttributes.SAMPLE_CODE to when {
                        index < MAX_STACKTRACE_COUNT -> "0"
                        else -> "1"
                    }
                )
            )

            // assert interval time
            val expectedTime = startTime + THREAD_BLOCKAGE_THRESHOLD_MS + ((index + 1) * INTERVAL_MS)
            assertEquals(expectedTime, event.timestampNanos?.nanosToMillis())
        }
    }

    /**
     * Triggers a thread blockage by simulating the main thread getting blocked & unblocked. Time is controlled
     * with a fake Clock instance & a blockable executor that runs the blockage checks.
     */
    private fun triggerThreadBlockage(
        sampleCount: Int,
        intervalMs: Long = INTERVAL_MS,
        incomplete: Boolean = false,
        onSample: (index: Int, takeSample: () -> Unit) -> Unit = { _, takeSample -> takeSample() },
    ) {
        testRule.services.threadBlockageService?.simulateTargetThreadResponse()
        with(watchdogExecutor) {
            blockingMode = true

            // increase time by initial delay, and kick off check that marks thread as blocked
            moveForwardAndRunBlocked(0)
            moveForwardAndRunBlocked(THREAD_BLOCKAGE_THRESHOLD_MS)

            // run the thread block check & create a sample
            repeat(sampleCount) { index ->
                onSample(index) { moveForwardAndRunBlocked(intervalMs) }
            }

            if (!incomplete) {
                // simulate the main thread becoming responsive again, ending the interval
                testRule.services.threadBlockageService?.simulateTargetThreadResponse()
            }

            blockingMode = false
            runCurrentlyBlocked()
        }
    }

    private fun Envelope<SessionPartPayload>.findThreadBlockageSpans() = checkNotNull(data.spans?.filter { it.name == SPAN_NAME })

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-{1}")
        fun modes(): List<Array<Any>> = PersistenceMode.parameters(OtelSdkMode.entries)
    }
}
