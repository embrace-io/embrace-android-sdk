package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.opentelemetry.kotlin.tracing.data.SpanData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The two numbers that tie a span to the change log, as Embrace's payload and an app's own span exporter get them, and the values
 * the verbose rendering adds for the exporter alone.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateSpanLinkExportTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(workersToFake = listOf(Worker.Background.NonIoRegWorker)).apply {
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
        }
    }

    private val appSpans = RecordingAppSpanExporter()

    @Test
    fun `a span always gets its start number, and its end number only after a change during the span`() {
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            preSdkStartAction = { embrace.addSpanExporter(appSpans) },
            testCaseAction = {
                recordSession {
                    reportTest("a")
                    val changed = embrace.startSpan("changed")
                    reportTest("b")
                    clock.tick(10)
                    changed.stop()
                    val unchanged = embrace.startSpan("unchanged")
                    clock.tick(10)
                    unchanged.stop()
                    embrace.startSpan("running")
                    clock.tick(10)
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val seqA = session.seqOfChange(TEST_STATE, "a")
                val seqB = session.seqOfChange(TEST_STATE, "b")

                session.assertStoredNumbers("changed", seqA, seqB)
                session.assertStoredNumbers("unchanged", seqB, null)
                appSpans.awaitSpan("changed").assertExportedNumbers(seqA, seqB)
                appSpans.awaitSpan("unchanged").assertExportedNumbers(seqB, null)

                // a span still running as its part ends is delivered as a snapshot that already carries its start number
                val running = session.data.spanSnapshots.orEmpty().single { it.name == "running" }
                assertEquals(seqB.toString(), running.attributes.payloadAttribute(StateAttributeKeys.SEQ))
                assertNull(running.attributes.payloadAttribute(StateAttributeKeys.END_SEQ))
            },
        )
    }

    @Test
    fun `a completed span recorded later is numbered by the times it was given`() {
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            preSdkStartAction = { embrace.addSpanExporter(appSpans) },
            testCaseAction = {
                recordSession {
                    reportTest("a")
                    val startMs = clock.tick(10)
                    reportTest("b")
                    val endMs = clock.tick(10)
                    reportTest("c")
                    clock.tick(10)
                    embrace.recordCompletedSpan("after-the-fact", startMs, endMs)
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val seqA = session.seqOfChange(TEST_STATE, "a")
                val seqB = session.seqOfChange(TEST_STATE, "b")
                session.assertStoredNumbers("after-the-fact", seqA, seqB)
                appSpans.awaitSpan("after-the-fact").assertExportedNumbers(seqA, seqB)
            },
        )
    }

    @Test
    fun `a span that started before the oldest change the SDK still holds has neither number`() {
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            preSdkStartAction = { embrace.addSpanExporter(appSpans) },
            testCaseAction = {
                recordSession {
                    val startMs = clock.tick(10)
                    var recentStartMs = 0L
                    repeat(CHANGES_PAST_WINDOW) { index ->
                        reportTest("value-$index")
                        if (index == CHANGES_PAST_WINDOW - 3) {
                            recentStartMs = clock.now()
                        }
                    }
                    val endMs = clock.tick(10)
                    embrace.recordCompletedSpan("too-old", startMs, endMs)
                    // a span that starts inside the window is still linked, so the one above is unlinked for its age alone
                    embrace.recordCompletedSpan("recent", recentStartMs, endMs)
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                session.assertStoredNumbers("too-old", null, null)
                appSpans.awaitSpan("too-old").assertExportedNumbers(null, null)
                session.assertStoredNumbers(
                    "recent",
                    session.seqOfChange(TEST_STATE, "value-${CHANGES_PAST_WINDOW - 3}"),
                    session.seqOfChange(TEST_STATE, "value-${CHANGES_PAST_WINDOW - 1}"),
                )
            },
        )
    }

    @Test
    fun `in the verbose rendering an app's exporter gets a span's values at its start and end, and Embrace never does`() {
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            setupAction = { stateRenderingSetting = "verbose" },
            preSdkStartAction = { embrace.addSpanExporter(appSpans) },
            testCaseAction = {
                recordSession {
                    reportTest("a")
                    val span = embrace.startSpan("work")
                    reportTest(GENERATED_VALUE)
                    clock.tick(10)
                    span.stop()
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val seqA = session.seqOfChange(TEST_STATE, "a")
                val seqB = session.seqOfChange(TEST_STATE, GENERATED_VALUE.toString())
                session.assertStoredNumbers("work", seqA, seqB)
                session.data.spans.orEmpty().plus(session.data.spanSnapshots.orEmpty()).forEach { span ->
                    val values = span.stateStemAttributeKeys().filter { it.isValueKey() }
                    assertEquals("${span.name} carries $values", emptyList<String>(), values)
                }

                val exported = appSpans.awaitSpan("work")
                exported.assertExportedNumbers(seqA, seqB)
                val valueKeys = exported.attributes.keys.stateStemKeys().filter { it.isValueKey() }
                val startKeys = valueKeys.filter {
                    it.startsWith(StateAttributeKeys.VALUE_PREFIX) || it.startsWith(StateAttributeKeys.VALUE_TYPE_PREFIX)
                }
                assertEquals(
                    "start values come first",
                    startKeys,
                    valueKeys.take(startKeys.size),
                )
                assertEquals("a", exported.attributes[StateAttributeKeys.VALUE_PREFIX + TEST_STATE])
                assertEquals(GENERATED_VALUE.toString(), exported.attributes[StateAttributeKeys.END_VALUE_PREFIX + TEST_STATE])
                assertEquals(
                    StateAttributeKeys.SYSTEM_VALUE_TYPE,
                    exported.attributes[StateAttributeKeys.END_VALUE_TYPE_PREFIX + TEST_STATE],
                )
                assertEquals(
                    listOf(StateAttributeKeys.END_VALUE_TYPE_PREFIX + TEST_STATE, StateAttributeKeys.END_VALUE_PREFIX + TEST_STATE),
                    valueKeys.drop(startKeys.size),
                )
                val stored = session.findSpanByName(StateAttributeKeys.CHANGE_LOG_SPAN_NAME)
                val statesWithValues = stored.attributes.orEmpty()
                    .count { it.key?.startsWith(StateAttributeKeys.INITIAL_VALUE_PREFIX) == true }
                assertTrue(startKeys.count { it.startsWith(StateAttributeKeys.VALUE_PREFIX) } >= statesWithValues)
            },
        )
    }

    private fun EmbraceActionInterface.reportTest(value: Any) {
        findDataSource<TestStateDataSource>().onStateChange(value, clock.tick(1))
    }

    private fun Envelope<SessionPartPayload>.assertStoredNumbers(name: String, seq: Long?, endSeq: Long?) {
        val span: Span = findSpanByName(name)
        assertEquals(name, seq?.toString(), span.attributes.payloadAttribute(StateAttributeKeys.SEQ))
        assertEquals(name, endSeq?.toString(), span.attributes.payloadAttribute(StateAttributeKeys.END_SEQ))
        val expectedKeys = listOfNotNull(seq?.let { StateAttributeKeys.SEQ }, endSeq?.let { StateAttributeKeys.END_SEQ })
        assertEquals(name, expectedKeys, span.stateStemAttributeKeys())
    }

    private fun SpanData.assertExportedNumbers(seq: Long?, endSeq: Long?) {
        assertEquals(name, seq, attributes[StateAttributeKeys.SEQ])
        assertEquals(name, endSeq, attributes[StateAttributeKeys.END_SEQ])
    }

    private fun String.isValueKey(): Boolean = VALUE_PREFIXES.any { startsWith(it) }

    private companion object {
        const val TEST_STATE = "test"
        const val CHANGES_PAST_WINDOW = 70
        val GENERATED_VALUE = TestStateValue.SystemValue("b")
        val VALUE_PREFIXES = listOf(
            StateAttributeKeys.VALUE_PREFIX,
            StateAttributeKeys.VALUE_TYPE_PREFIX,
            StateAttributeKeys.END_VALUE_PREFIX,
            StateAttributeKeys.END_VALUE_TYPE_PREFIX,
        )
    }
}
