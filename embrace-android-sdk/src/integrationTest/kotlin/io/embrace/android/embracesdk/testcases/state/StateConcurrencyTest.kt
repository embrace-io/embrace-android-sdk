package io.embrace.android.embracesdk.testcases.state

import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.WideLimitStateDataSource
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.findChangeLog
import io.embrace.android.embracesdk.testframework.assertions.listedSequences
import io.embrace.android.embracesdk.testframework.assertions.listedValuesOf
import io.embrace.android.embracesdk.testframework.assertions.packedValues
import io.embrace.android.embracesdk.testframework.assertions.stateRecorderRemoteConfig
import io.embrace.android.embracesdk.testframework.assertions.valuesAt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * States that change on several threads at once, while logs are made on another.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateConcurrencyTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR)

    @Test
    fun `concurrent reporters get unique ordered sequence numbers`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    val wide = findDataSource<WideLimitStateDataSource>()
                    val test = findDataSource<TestStateDataSource>()
                    val now = clock.now()
                    val start = CyclicBarrier(THREADS + 1)
                    val threads = List(THREADS) { index ->
                        thread {
                            start.await()
                            repeat(CHANGES_PER_THREAD) { wide.onStateChange("thread-$index-change-$it", now) }
                        }
                    } + thread {
                        start.await()
                        repeat(TEST_STATE_CHANGES) { test.onStateChange("test-change-$it", now) }
                    }
                    threads.forEach(Thread::join)
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().findChangeLog()
                val sequences = changeLog.listedSequences()

                assertEquals(THREADS * CHANGES_PER_THREAD, changeLog.listedValuesOf("test-wide").size)
                assertEquals(TEST_STATE_CHANGES, changeLog.listedValuesOf("test").size)
                assertEquals(sequences.sorted(), sequences)
                assertEquals(sequences.size, sequences.toSet().size)
                // each thread's own changes are in the order it made them
                repeat(THREADS) { index ->
                    assertEquals(
                        List(CHANGES_PER_THREAD) { "thread-$index-change-$it" },
                        changeLog.listedValuesOf("test-wide").filter { checkNotNull(it).startsWith("thread-$index-") },
                    )
                }
            },
        )
    }

    @Test
    fun `stamps taken during concurrent changes are consistent snapshots`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            testCaseAction = {
                recordSession {
                    val wide = findDataSource<WideLimitStateDataSource>()
                    val test = findDataSource<TestStateDataSource>()
                    val now = clock.now()
                    val start = CyclicBarrier(3)
                    val logging = AtomicBoolean(true)
                    val changers = listOf(
                        thread {
                            start.await()
                            // changes for as long as logs are being made, short of the number a part will list
                            var change = 0
                            while (logging.get() && change < CHANGES_UNDER_LOGS) {
                                wide.onStateChange("wide-${change++}", now)
                                Thread.yield()
                            }
                        },
                        thread {
                            start.await()
                            repeat(TEST_STATE_CHANGES) {
                                test.onStateChange("test-$it", now)
                                Thread.yield()
                            }
                        },
                    )
                    start.await()
                    repeat(LOGS) {
                        val seen = wide.getCurrentStateValue()
                        embrace.logInfo("log-$it")
                        // let the other threads move on before the next log, so the logs are spread over the changes
                        while (changers.first().isAlive && wide.getCurrentStateValue() == seen) {
                            Thread.yield()
                        }
                    }
                    logging.set(false)
                    changers.forEach(Thread::join)
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().findChangeLog()
                // more logs than one batch holds
                val logs = getLogEnvelopes(2).flatMap { it.data.logs.orEmpty() }.filter { it.body.orEmpty().startsWith("log-") }

                assertEquals(LOGS, logs.size)
                logs.forEach { log ->
                    val sequence = checkNotNull(log.attribute("emb.app.state.seq")).toLong()
                    assertEquals(log.body, changeLog.valuesAt(sequence), log.packedValues())
                }
                // the logs did see the states move, so the comparison above is not of one unchanging set of values
                assertTrue(logs.map { it.attribute("emb.app.state.seq") }.toSet().size > 1)
            },
        )
    }

    private companion object {
        const val THREADS = 4
        const val CHANGES_PER_THREAD = 500
        const val TEST_STATE_CHANGES = 90
        const val CHANGES_UNDER_LOGS = 8_000
        const val LOGS = 80
    }
}
