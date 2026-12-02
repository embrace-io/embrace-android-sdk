package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.payload.SpanEvent
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.StateText
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.MessageDigest

/**
 * What a session part that ends while its process lives on delivers of state: its change log, built from the part's
 * journal as the payload is prepared, and how one part's log follows on from the last.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateChangeLogDeliveryTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(workersToFake = listOf(Worker.Background.NonIoRegWorker)).apply {
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
        }
    }

    @Test
    fun `a part delivered in its own process ends with one change log that no app exporter receives`() {
        testRule.runTest(
            persistedRemoteConfig = v2Config(),
            testCaseAction = {
                recordSession {
                    reportTestState("first")
                    reportTestState("second")
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val spans = checkNotNull(envelope.data.spans)
                val changeLog = spans.last()
                val sessionSpan = envelope.findSessionPartSpan()

                assertEquals(StateAttributeKeys.CHANGE_LOG_SPAN_NAME, changeLog.name)
                assertEquals(1, spans.count { it.name == StateAttributeKeys.CHANGE_LOG_SPAN_NAME })
                assertEquals("state", changeLog.attr("emb.type"))
                assertEquals("true", changeLog.attr("emb.private"))
                listOf(
                    EmbSessionAttributes.EMB_PROCESS_IDENTIFIER,
                    EmbSessionAttributes.EMB_SESSION_PART_ID,
                    EmbSessionAttributes.EMB_USER_SESSION_ID,
                ).forEach { key ->
                    assertEquals(key, sessionSpan.attr(key), changeLog.attr(key))
                }
                assertEquals(sessionSpan.startTimeNanos, changeLog.startTimeNanos)
                assertEquals(sessionSpan.endTimeNanos, changeLog.endTimeNanos)
                assertEquals("0000000000000000", changeLog.parentSpanId)
                assertNull(changeLog.links)
                assertEquals(Span.Status.UNSET, changeLog.status)
                assertNull(changeLog.attr(StateAttributeKeys.TRUNCATED))

                // the part opened after the data sources started, so each state's first value is an opening value
                assertEquals("UNKNOWN", changeLog.attr(StateAttributeKeys.INITIAL_VALUE_PREFIX + TEST_STATE))
                assertEquals("1", changeLog.attr(StateAttributeKeys.NOT_IN_SESSION_COUNT_PREFIX + TEST_STATE))
                listOf(TEST_STATE, "network", "power", "screen-automatic").forEach { name ->
                    assertTrue(name, changeLog.attr(StateAttributeKeys.INITIAL_VALUE_PREFIX + name) != null)
                }
                assertEquals(
                    StateAttributeKeys.SYSTEM_VALUE_TYPE,
                    changeLog.attr(StateAttributeKeys.INITIAL_VALUE_TYPE_PREFIX + "screen-automatic"),
                )
                val initialSeq = checkNotNull(changeLog.attr(StateAttributeKeys.INITIAL_SEQ)).toLong()
                val testChanges = changeLog.changesOf(TEST_STATE)
                assertEquals(listOf("first", "second"), testChanges.map { it.attr(StateAttributeKeys.NEW_VALUE) })
                val seqs = changeLog.events.orEmpty().map { checkNotNull(it.attr(StateAttributeKeys.SEQ)).toLong() }
                assertEquals(seqs.sorted(), seqs)
                assertTrue(seqs.all { it > initialSeq })
            },
            otelExportAssertion = {
                awaitSpans(0) { it.name == StateAttributeKeys.CHANGE_LOG_SPAN_NAME }
            },
        )
    }

    @Test
    fun `the change log's trace and span ids are the hash of its part's id`() {
        testRule.runTest(
            persistedRemoteConfig = v2Config(),
            testCaseAction = {
                recordSession { reportTestState("hashed") }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val partId = checkNotNull(envelope.findSessionPartSpan().attr(EmbSessionAttributes.EMB_SESSION_PART_ID))
                assertTrue(partId, partId.matches(Regex("[0-9A-F]{32}")))

                val digest = MessageDigest.getInstance("SHA-256").digest("states:$partId".toByteArray(Charsets.UTF_8))
                val changeLog = envelope.changeLog()
                assertEquals(digest.copyOfRange(0, 16).toLowerHex(), changeLog.traceId)
                assertEquals(digest.copyOfRange(16, 24).toLowerHex(), changeLog.spanId)
            },
        )
    }

    @Test
    fun `changes made between two parts are counted on the next part, whose log opens where the last closed`() {
        testRule.runTest(
            persistedRemoteConfig = v2Config(),
            testCaseAction = {
                recordSession {
                    reportTestState("in-first-part-1")
                    reportTestState("in-first-part-2")
                }
                // background activity is not captured, so no part is running now
                reportTestState("between-parts-1")
                reportTestState("between-parts-2")
                recordSession {
                    reportTestState("in-second-part")
                }
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2).map { it.changeLog() }

                // the first part ended with no part after it, and its log was still closed in full
                assertNull(first.attr(StateAttributeKeys.TRUNCATED))
                assertEquals(Span.Status.UNSET, first.status)

                val firstValues = first.changesOf(TEST_STATE).map { it.attr(StateAttributeKeys.NEW_VALUE) }
                val secondValues = second.changesOf(TEST_STATE).map { it.attr(StateAttributeKeys.NEW_VALUE) }
                assertEquals(listOf("in-first-part-1", "in-first-part-2"), firstValues)
                assertEquals(listOf("in-second-part"), secondValues)

                assertEquals("2", second.attr(StateAttributeKeys.NOT_IN_SESSION_COUNT_PREFIX + TEST_STATE))
                assertEquals("between-parts-2", second.attr(StateAttributeKeys.INITIAL_VALUE_PREFIX + TEST_STATE))

                val notInSession = second.attributes.orEmpty()
                    .filter { it.key?.startsWith(StateAttributeKeys.NOT_IN_SESSION_COUNT_PREFIX) == true }
                    .sumOf { checkNotNull(it.data).toLong() }
                assertEquals(first.lastSeq(), checkNotNull(second.attr(StateAttributeKeys.INITIAL_SEQ)).toLong() - notInSession)
            },
        )
    }

    @Test
    fun `parts that follow each other directly chain with no changes outside a part`() {
        testRule.runTest(
            persistedRemoteConfig = v2Config(backgroundActivity = true),
            testCaseAction = {
                recordSession { reportTestState("first-foreground") }
                reportTestState("in-background")
                recordSession { reportTestState("second-foreground") }
            },
            assertAction = {
                val parts = (getSessionEnvelopes(2) + getSessionEnvelopes(2, state = ProcessState.BACKGROUND))
                    .sortedBy { it.findSessionPartSpan().startTimeNanos }
                val logs = parts.map { it.changeLog() }

                // the process's first part opened before any state had a value
                assertEquals("0", logs.first().attr(StateAttributeKeys.INITIAL_SEQ))
                assertTrue(logs.first().keysStartingWith(StateAttributeKeys.INITIAL_VALUE_PREFIX).isEmpty())
                assertNull(parts.first().findSessionPartSpan().attr(StateAttributeKeys.SEQ))

                logs.zipWithNext { before, after ->
                    assertTrue(after.keysStartingWith(StateAttributeKeys.NOT_IN_SESSION_COUNT_PREFIX).isEmpty())
                    assertEquals(before.lastSeq(), checkNotNull(after.attr(StateAttributeKeys.INITIAL_SEQ)).toLong())
                }
                val backgroundValues = logs.flatMap { log -> log.changesOf(TEST_STATE).map { it.attr(StateAttributeKeys.NEW_VALUE) } }
                assertTrue(backgroundValues.contains("in-background"))
            },
        )
    }

    @Test
    fun `the part after one that reached a limit starts from its last number, refused changes included`() {
        val refused = 5
        testRule.runTest(
            persistedRemoteConfig = v2Config(backgroundActivity = true),
            testCaseAction = {
                recordSession {
                    repeat(TEST_STATE_LIMIT + refused) { reportTestState("over-the-limit-$it") }
                }
                recordSession { reportTestState("next-foreground") }
            },
            assertAction = {
                val logs = (getSessionEnvelopes(2) + getSessionEnvelopes(2, state = ProcessState.BACKGROUND))
                    .sortedBy { it.findSessionPartSpan().startTimeNanos }
                    .map { it.changeLog() }

                val limited = logs.single { it.attr(StateAttributeKeys.DROPPED_CHANGES) != null }
                assertEquals(refused.toString(), limited.attr(StateAttributeKeys.DROPPED_CHANGES))
                assertTrue(logs.indexOf(limited) < logs.lastIndex)
                logs.zipWithNext { before, after ->
                    assertEquals(before.lastSeq(), checkNotNull(after.attr(StateAttributeKeys.INITIAL_SEQ)).toLong())
                }
            },
        )
    }

    /**
     * Pins a known shortfall: the first part's span is made as the SDK starts, while its journal opens at the first foreground,
     * once the data sources have given values. Fixing either end makes this fail.
     */
    @Test
    fun `a cold start's first foreground part has no number on its span though its log begins above zero`() {
        testRule.runTest(
            persistedRemoteConfig = v2Config(),
            testCaseAction = {
                recordSession()
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.changeLog()

                assertNull(envelope.findSessionPartSpan().attr(StateAttributeKeys.SEQ))
                assertTrue(checkNotNull(changeLog.attr(StateAttributeKeys.INITIAL_SEQ)).toLong() > 0)
                assertTrue(changeLog.keysStartingWith(StateAttributeKeys.INITIAL_VALUE_PREFIX).isNotEmpty())
            },
        )
    }

    @Test
    fun `a state past its own limit is counted with its drops and its final value on a whole log`() {
        val changes = 105
        val reportedDrops = 3
        testRule.runTest(
            persistedRemoteConfig = v2Config(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("with-drops", clock.tick(1), droppedTransitions = reportedDrops)
                    repeat(changes) { reportTestState("value-$it") }
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val listed = changeLog.changesOf(TEST_STATE)
                val refused = changes + 1 - TEST_STATE_LIMIT

                assertEquals(TEST_STATE_LIMIT, listed.size)
                assertNull(changeLog.attr(StateAttributeKeys.TRUNCATED))
                assertEquals(TEST_STATE_LIMIT.toString(), changeLog.attr(StateAttributeKeys.CHANGE_LIMIT_PREFIX + TEST_STATE))
                assertEquals((refused + reportedDrops).toString(), changeLog.attr(StateAttributeKeys.DROPPED_COUNT_PREFIX + TEST_STATE))
                assertEquals(refused.toString(), changeLog.attr(StateAttributeKeys.DROPPED_CHANGES))
                assertEquals("value-${changes - 1}", changeLog.attr(StateAttributeKeys.FINAL_VALUE_PREFIX + TEST_STATE))
                val lastListedSeq = checkNotNull(listed.last().attr(StateAttributeKeys.SEQ)).toLong()
                assertEquals(
                    (lastListedSeq + refused).toString(),
                    changeLog.attr(StateAttributeKeys.FINAL_SEQ_PREFIX + TEST_STATE),
                )
                assertNull(changeLog.attr(StateAttributeKeys.GLOBAL_CHANGE_LIMIT))
                // the change that carried drops lost its own attributes, and the refused ones are not listed
                assertEquals("with-drops", listed.first().attr(StateAttributeKeys.NEW_VALUE))
            },
        )
    }

    @Test
    fun `a span's start and end numbers are looked up in the change log that ships with it to recover its values`() {
        testRule.runTest(
            persistedRemoteConfig = v2Config(),
            testCaseAction = {
                recordSession {
                    reportTestState("at-span-start")
                    val span = checkNotNull(embrace.startSpan("read-against-state"))
                    reportTestState("while-span-runs")
                    reportTestState("at-span-end")
                    clock.tick(10)
                    span.stop()
                    reportTestState("after-span")
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.changeLog()
                val span = checkNotNull(envelope.data.spans).single { it.name == "read-against-state" }
                val startSeq = checkNotNull(span.attr(StateAttributeKeys.SEQ)).toLong()
                val endSeq = checkNotNull(span.attr(StateAttributeKeys.END_SEQ)).toLong()

                assertEquals("at-span-start", changeLog.testValueAt(startSeq))
                assertEquals("at-span-end", changeLog.testValueAt(endSeq))
                val between = changeLog.changesOf(TEST_STATE)
                    .filter { checkNotNull(it.attr(StateAttributeKeys.SEQ)).toLong() in (startSeq + 1)..endSeq }
                    .map { it.attr(StateAttributeKeys.NEW_VALUE) }
                assertEquals(listOf("while-span-runs", "at-span-end"), between)
            },
        )
    }

    @Test
    fun `a value past the length limit is listed cut`() {
        val longValue = "x".repeat(StateText.MAX_VALUE_LENGTH + 500)
        testRule.runTest(
            persistedRemoteConfig = v2Config(),
            testCaseAction = {
                recordSession { reportTestState(longValue) }
            },
            assertAction = {
                val change = getSingleSessionEnvelope().changeLog().changesOf(TEST_STATE).single()
                val listed = checkNotNull(change.attr(StateAttributeKeys.NEW_VALUE))
                assertEquals(StateText.MAX_VALUE_LENGTH, listed.length)
                assertTrue(longValue.startsWith(listed.removeSuffix("...")))
            },
        )
    }

    /**
     * The test state's value as of the change numbered [seq]: its last listed change at or before it, or its opening value.
     */
    private fun Span.testValueAt(seq: Long): String? =
        changesOf(TEST_STATE).lastOrNull { checkNotNull(it.attr(StateAttributeKeys.SEQ)).toLong() <= seq }
            ?.attr(StateAttributeKeys.NEW_VALUE)
            ?: attr(StateAttributeKeys.INITIAL_VALUE_PREFIX + TEST_STATE)

    private fun EmbraceActionInterface.reportTestState(value: String) {
        findDataSource<TestStateDataSource>().onStateChange(value, clock.tick(10))
    }

    private fun v2Config(backgroundActivity: Boolean = false) = RemoteConfig(
        pctStateV2Enabled = 100.0f,
        pctMultiFilePersistenceEnabled = 100.0f,
        backgroundActivityConfig = BackgroundActivityRemoteConfig(if (backgroundActivity) 100.0f else 0.0f),
    )

    private fun Envelope<SessionPartPayload>.changeLog(): Span {
        val last = checkNotNull(data.spans).last()
        assertEquals(StateAttributeKeys.CHANGE_LOG_SPAN_NAME, last.name)
        return last
    }

    /**
     * The number of the last change made while the part's log was open: the opening number, plus every change it lists
     * and every change a limit refused.
     */
    private fun Span.lastSeq(): Long =
        checkNotNull(attr(StateAttributeKeys.INITIAL_SEQ)).toLong() + events.orEmpty().size +
            (attr(StateAttributeKeys.DROPPED_CHANGES)?.toLong() ?: 0L)

    private fun Span.changesOf(name: String) = events.orEmpty().filter { it.name == StateAttributeKeys.CHANGE_LOG_EVENT_PREFIX + name }

    private fun Span.attr(key: String): String? = attributes?.findAttributeValue(key)

    private fun Span.keysStartingWith(stem: String): List<String> =
        attributes.orEmpty().mapNotNull { it.key }.filter { it.startsWith(stem) }

    private fun SpanEvent.attr(key: String): String? = attributes?.findAttributeValue(key)

    private fun ByteArray.toLowerHex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        const val TEST_STATE = "test"
        const val TEST_STATE_LIMIT = 100
    }
}
