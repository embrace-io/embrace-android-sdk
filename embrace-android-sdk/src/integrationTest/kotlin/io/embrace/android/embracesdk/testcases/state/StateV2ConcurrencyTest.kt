package io.embrace.android.embracesdk.testcases.state

import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.KeyedStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * App state reported, logged and traced from several real threads at once, with the SDK's own workers on their real threads.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateV2ConcurrencyTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR)

    @Test
    fun `changes racing on several threads are each numbered once and listed in that order and every log holds one moment`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val test = findDataSource<TestStateDataSource>()
                    val keyed = findDataSource<KeyedStateDataSource>()
                    val hosted = EmbraceInternalApi.internalInterface
                    val go = CountDownLatch(1)
                    val racers = listOf<() -> Unit>(
                        { repeat(CHANGES) { test.onStateChange("t$it", clock.now()) } },
                        { repeat(CHANGES) { keyed.onStateChange("k$it", clock.now()) } },
                        { repeat(CHANGES) { hosted.reportState("screen-automatic", "s$it", clock.now()) } },
                        { repeat(LOGS) { embrace.logMessage("log-$it", Severity.INFO) } },
                        { repeat(LOGS) { embrace.logMessage("other-log-$it", Severity.WARNING) } },
                        { repeat(SPANS) { embrace.startSpan("span-$it")?.stop() } },
                    ).map { work ->
                        thread {
                            go.await()
                            work()
                        }
                    }
                    go.countDown()
                    racers.forEach(Thread::join)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.changeLog()
                val events = checkNotNull(changeLog.events)

                // no number is used twice, and the list is in the order of the numbers
                val numbers = events.map { it.sequence() }
                assertEquals(numbers.toSet().size, numbers.size)
                assertEquals(numbers.sorted(), numbers)

                // every change each thread made is there, in the order that thread made them
                mapOf("test" to "t", KeyedStateDataSource.STATE_NAME to "k", "screen-automatic" to "s").forEach { (state, prefix) ->
                    val listed = events.filter { it.stateName() == state }
                        .mapNotNull { it.attr("emb.app.state.new_value") }
                        .filter { it.startsWith(prefix) && it.drop(1).toIntOrNull() != null }
                    assertEquals(state, List(CHANGES) { "$prefix$it" }, listed)
                }

                // replaying the listed changes up to a log's sequence number must give exactly the values packed on that log
                // the logs leave in batches of fifty
                val logs = getLogEnvelopes(2, false).flatMap { envelope -> envelope.getLogs { it.body?.contains("log-") == true } }
                assertEquals(LOGS * 2, logs.size)
                logs.forEach { log ->
                    val number = checkNotNull(log.attr("emb.app.state.seq")).toLong()
                    val stamped = unpackStates(checkNotNull(log.attr("emb.app.state.packed"))).mapValues { it.value.removePrefix("~") }
                    assertEquals(log.body, changeLog.valuesAt(number), stamped)
                }

                // and each span's number is one the change log can resolve
                val opensAt = checkNotNull(changeLog.attr("emb.app.state.initial_seq")).toLong()
                val spans = part.data.spans.orEmpty().filter { it.name?.startsWith("span-") == true }
                assertEquals(SPANS, spans.size)
                spans.forEach { span ->
                    val started = checkNotNull(span.attr("emb.app.state.seq")).toLong()
                    val ended = span.attr("emb.app.state.end_seq")?.toLong() ?: started
                    assertTrue(span.name, started >= opensAt && ended >= started && ended <= numbers.last())
                }
            },
        )
    }

    private companion object {
        const val CHANGES = 90
        const val LOGS = 40
        const val SPANS = 60
    }
}
