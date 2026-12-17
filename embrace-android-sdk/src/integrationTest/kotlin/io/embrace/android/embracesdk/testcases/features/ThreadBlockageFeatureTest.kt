package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.assertions.assertMatches
import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbAnrAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.LifecycleTrackerMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.blockMainThread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

private const val INTERVAL_MS = 100L
private const val THREAD_BLOCKAGE_THRESHOLD_MS = 1000L
private const val MAX_SAMPLE_COUNT = 80
private const val MAX_INTERVAL_COUNT = 5
private const val SPAN_NAME = "emb-thread-blockage"

@RunWith(ParameterizedRobolectricTestRunner::class)
internal class ThreadBlockageFeatureTest(
    private val otelSdkMode: OtelSdkMode,
) {

    private lateinit var watchdogExecutor: BlockingScheduledExecutorService
    private var startTimeMs: Long = 0L

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode, lifecycleTrackerMode = LifecycleTrackerMode.ANDROIDX) {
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
            },
            otelExportAssertion = {
                awaitSpansWithType(intervalCount, EmbType.Performance.ThreadBlockage)
            }
        )
    }

    @Test
    fun `in progress thread blockage added to payload`() {
        val sampleCount = 10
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
    fun `thread blockage across a session part boundary is added to both payloads`() {
        val sampleCount = 10
        var endTime: Long = -1
        var unblockedTime: Long = -1

        testRule.runTest(
            persistedRemoteConfig = RemoteConfig(backgroundActivityConfig = BackgroundActivityRemoteConfig(100f)),
            testCaseAction = {
                recordSession {
                    triggerThreadBlockage(sampleCount, incomplete = true)
                }.let {
                    startTimeMs = it.actionTimeMs
                    endTime = it.endTimeMs
                }
                clock.tick(50)
                unblockedTime = clock.now()
                testRule.services.threadBlockageService?.simulateTargetThreadResponse()
                recordSession()
            },
            assertAction = {
                val foreground = getSessionEnvelopes(2).flatMap { it.findThreadBlockageSpans() }.single()
                val background = getSessionEnvelopes(2, ProcessState.Background).flatMap { it.findThreadBlockageSpans() }.single()
                assertThreadBlockageReceived(foreground, startTimeMs, sampleCount, endTime = endTime)
                assertThreadBlockageReceived(background, startTimeMs, sampleCount, endTime = unblockedTime)
                assertNotEquals(foreground.spanId, background.spanId)
            }
        )
    }

    private fun assertThreadBlockageReceived(
        span: Span,
        startTime: Long,
        sampleCount: Int,
        expectedIntervalCode: String = "0",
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
        assertEquals(if (expectedIntervalCode == "0") sampleCount else 0, events.size)

        events.forEachIndexed { index, event ->
            assertEquals("perf.thread_blockage_sample", event.name)

            // assert attributes
            event.attributes?.assertMatches(
                mapOf(
                    "emb.type" to "perf.thread_blockage_sample",
                    EmbAnrAttributes.SAMPLE_OVERHEAD to 0,
                    EmbAnrAttributes.SAMPLE_CODE to when {
                        index < MAX_SAMPLE_COUNT -> "0"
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
    private fun triggerThreadBlockage(sampleCount: Int, incomplete: Boolean = false) {
        watchdogExecutor.blockingMode = true
        testRule.blockMainThread(sampleCount)
        if (!incomplete) {
            // simulate the main thread becoming responsive again, ending the interval
            testRule.services.threadBlockageService?.simulateTargetThreadResponse()
        }
        watchdogExecutor.blockingMode = false
        watchdogExecutor.runCurrentlyBlocked()
    }

    private fun Envelope<SessionPartPayload>.findThreadBlockageSpans() = checkNotNull(data.spans?.filter { it.name == SPAN_NAME })

    internal companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
