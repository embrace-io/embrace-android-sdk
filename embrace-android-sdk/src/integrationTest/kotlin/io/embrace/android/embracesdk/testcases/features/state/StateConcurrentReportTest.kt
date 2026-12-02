package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
internal class StateConcurrentReportTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = stateCaptureTestRule()

    @Test
    fun `concurrent reports from multiple threads each get a unique number, and log stamps agree with the history`() {
        val names = (1..THREADS).map { "worker-$it" }
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val declarations = names.map { eventBus.declareState(it, limit = 1_000) }
                    val start = CountDownLatch(1)
                    val reporters = declarations.map { declaration ->
                        thread {
                            start.await()
                            repeat(CHANGES_PER_THREAD) { change ->
                                eventBus.updateState(declaration, "${declaration.name}-$change", clock.now())
                            }
                        }
                    }
                    val logger = thread {
                        start.await()
                        repeat(LOGS) { embrace.logInfo("during concurrent changes") }
                    }
                    start.countDown()
                    (reporters + logger).forEach(Thread::join)
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().stateChangeLog()
                val numbers = changeLog.allStateChanges().map { it.seq() }
                assertEquals(numbers.size, numbers.toSet().size)
                assertEquals(numbers.sorted(), numbers)
                names.forEach { name ->
                    val values = changeLog.stateChanges(name).map { it.newValue() }
                    assertEquals((0 until CHANGES_PER_THREAD).map { "$name-$it" }, values)
                }

                val logs = getSingleLogEnvelope().getLogs { it.body == "during concurrent changes" }
                assertEquals(LOGS, logs.size)
                logs.forEach { log ->
                    val seq = checkNotNull(log.stampedSeq())
                    assertEquals("at $seq", changeLog.valuesAt(seq), log.stampedValues())
                }
            },
        )
    }

    @Test
    fun `a log or span created between two changes one millisecond apart carries the earlier change's number`() {
        testRule.runTest(
            persistedRemoteConfig = stateCaptureV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val first = eventBus.declareState("first")
                    val second = eventBus.declareState("second")
                    eventBus.updateState(first, "a", clock.now())
                    embrace.logInfo("between the changes")
                    embrace.startSpan("between the changes")?.stop()
                    clock.tick(1)
                    eventBus.updateState(second, "b", clock.now())
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.stateChangeLog()
                val firstSeq = changeLog.stateChanges("first").single().seq()
                val secondSeq = changeLog.stateChanges("second").single().seq()
                assertTrue(secondSeq > firstSeq)

                val log = getSingleLogEnvelope().getLogs { it.body == "between the changes" }.single()
                assertEquals(firstSeq, log.stampedSeq())
                val span = envelope.data.spans.orEmpty().single { it.name == "between the changes" }
                assertEquals(firstSeq, span.linkedSeq())
            },
        )
    }

    private companion object {
        const val THREADS = 4
        const val CHANGES_PER_THREAD = 150
        const val LOGS = 30
    }
}
