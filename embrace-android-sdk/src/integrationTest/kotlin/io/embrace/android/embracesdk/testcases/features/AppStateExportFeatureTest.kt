package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.logging.data.LogRecordData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verifies what an app's own OpenTelemetry processors and exporters receive when state is journaled: plain per-state
 * attributes on each log, the start and end sequence numbers on each span, and a log event for every change in the
 * part's list. None of this ends up in Embrace's own payload.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStateExportFeatureTest(otelSdkMode: OtelSdkMode) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) { appStateSetup() }

    private val logExporter = FakeLogRecordExporter()
    private val spanExporter = FakeSpanExporter()

    @Test
    fun `app exporters receive plain state attributes, both sequence numbers, and one event per listed change`() {
        var listed: Map<Long, Pair<String, String>> = emptyMap()
        var openedAt: List<Long> = emptyList()
        var changeToBTimeMs = 0L
        testRule.runTest(
            persistedRemoteConfig = appStateConfig(backgroundActivity = false),
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    reportTestState("a")
                    embrace.logInfo("after-a")
                    val span = embrace.startSpan("across-b")
                    clock.tick(1)
                    changeToBTimeMs = clock.now()
                    reportTestState("b")
                    span.stop()
                }
                reportTestState("with-no-part")
                recordSession {
                    reportTestState("c")
                }
            },
            assertAction = {
                val changeLogs = getSessionEnvelopes(2).map { it.changeLog() }
                listed = changeLogs.flatMap(Span::changes).associate {
                    it.seq() to (it.stateName() to checkNotNull(it.attr(NEW_VALUE)))
                }
                openedAt = changeLogs.map { checkNotNull(it.attr(INITIAL_SEQ)).toLong() }

                // nothing made for the app's receivers reaches Embrace's payload, and no log there carries a plain value
                val embraceLogs = getLogEnvelopes(1).single().getLogs { true }
                assertTrue(embraceLogs.none { it.attr("emb.app.state.name") != null })
                assertTrue(embraceLogs.none { log -> log.attributes.orEmpty().any { it.key.orEmpty().startsWith(VALUE) } })
            },
            otelExportAssertion = {
                val exported = logExporter.exportedLogs.toList()

                // logs have one plain attribute per state and an integer sequence number, with no packed attribute
                val appLog = exported.single { it.body == "after-a" }
                assertEquals("a", appLog.attributes[VALUE + TEST_STATE])
                assertTrue(appLog.attributes[SEQ] is Long)
                assertEquals(listed.entries.single { it.value == TEST_STATE to "a" }.key, appLog.attributes[SEQ])
                assertFalse(appLog.attributes.containsKey(PACKED))

                // one event for each change a part lists, and for no other: not for one made with no part
                val changes = exported.filter { it.eventName == CHANGE_EVENT }
                assertEquals(listed.keys, changes.map { it.attributes[SEQ] as Long }.toSet())
                assertEquals(listed.size, changes.size)
                assertTrue(changes.none { it.attributes[NEW_VALUE] == "with-no-part" })
                changes.forEach { event ->
                    val (name, value) = checkNotNull(listed[event.attributes[SEQ] as Long])
                    assertEquals(name, event.attributes["emb.app.state.name"])
                    assertEquals(value, event.attributes[NEW_VALUE])
                }

                val changeToB = changes.single { it.attributes[NEW_VALUE] == "b" }
                assertEquals("a", changeToB.attributes["emb.app.state.previous_value"])
                assertEquals(changeToBTimeMs.millisToNanos(), changeToB.timestamp)
                changeToB.assertEventShape()

                // with the default rendering for apps that have log consumers, an event describes only the change
                assertTrue(changeToB.attributes.keys.none { it.startsWith(VALUE) })

                // a part starting with a value emits all state values once, as of its initial sequence number
                val snapshots = exported.filter { it.eventName == SNAPSHOT_EVENT }
                assertEquals(openedAt, snapshots.map { it.attributes[SEQ] as Long })
                assertEquals("UNKNOWN", snapshots.first().attributes[VALUE + TEST_STATE])
                assertEquals("with-no-part", snapshots.last().attributes[VALUE + TEST_STATE])
                snapshots.first().assertEventShape()

                // a span carries the two numbers as whole numbers, and in this rendering no values
                val across = spanExporter.exportedSpans.single { it.name == "across-b" }
                assertEquals(listed.entries.single { it.value == TEST_STATE to "a" }.key, across.attributes[SEQ])
                assertEquals(listed.entries.single { it.value == TEST_STATE to "b" }.key, across.attributes[END_SEQ])
                assertTrue(across.attributes.keys.none { it.startsWith(VALUE) || it.startsWith("emb.app.state.end_value.") })

                // the change log never reaches an exporter, no span for each state is made, and no span holds a list of changes
                assertTrue(spanExporter.exportedSpans.none { it.name.startsWith("emb-state") })
                assertTrue(spanExporter.exportedSpans.all { it.events.size <= MAX_EVENTS_ON_AN_EXPORTED_SPAN })

                // the process the numbers belong to is named once, where it does not change
                assertEquals(changeToB.attributes["emb.entity.id"], changeToB.resource.attributes["emb.process_identifier"])

                // every state attribute reaching the app's receivers is a string, an integer or a boolean
                val stateValues = (exported.map { it.attributes } + spanExporter.exportedSpans.map { it.attributes })
                    .flatMap { attributes -> attributes.filterKeys { it.startsWith(STATE_STEM) }.values }
                assertTrue(stateValues.all { it is String || it is Long || it is Boolean })
            },
        )
    }

    @Test
    fun `a change's event is created only after the journal write, even though the part is still open`() {
        val seenByProcessor = CopyOnWriteArrayList<String>()
        var eventsWhileHeld = -1
        var eventsOnceWritten = -1
        testRule.runTest(
            persistedRemoteConfig = appStateConfig(),
            preSdkStartAction = {
                embrace.addLogRecordProcessor(
                    FakeLogRecordProcessor { log ->
                        if (log.eventName == CHANGE_EVENT) {
                            seenByProcessor.add(log.attributes[NEW_VALUE].toString())
                        }
                    },
                )
            },
            testCaseAction = {
                recordSession {
                    val persistence = testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker)
                    persistence.blockingMode = true
                    reportTestState("held")
                    eventsWhileHeld = seenByProcessor.count { it == "held" }
                    persistence.blockingMode = false
                    persistence.runCurrentlyBlocked()
                    eventsOnceWritten = seenByProcessor.count { it == "held" }
                }
            },
            assertAction = {
                assertEquals(0, eventsWhileHeld)
                assertEquals(1, eventsOnceWritten)
                assertEquals(1, getSingleSessionEnvelope().changeLog().changes(TEST_STATE).count { it.attr(NEW_VALUE) == "held" })
            },
        )
    }

    @Test
    fun `an event reaches the app as soon as its change is written, with no later write to prompt it`() {
        val seenByProcessor = CopyOnWriteArrayList<String>()
        var eventsRightAfterTheChange = -1
        testRule.runTest(
            persistedRemoteConfig = appStateConfig(),
            preSdkStartAction = {
                embrace.addLogRecordProcessor(
                    FakeLogRecordProcessor { log ->
                        if (log.eventName == CHANGE_EVENT) {
                            seenByProcessor.add(log.attributes[NEW_VALUE].toString())
                        }
                    },
                )
            },
            testCaseAction = {
                recordSession {
                    reportTestState("only-change")
                    eventsRightAfterTheChange = seenByProcessor.count { it == "only-change" }
                }
            },
            assertAction = {
                assertEquals(1, eventsRightAfterTheChange)
                assertEquals(1, seenByProcessor.count { it == "only-change" })
            },
        )
    }

    /**
     * An event emitted for the app's receivers is an INFO-level log with an event name and little else: no body, span or
     * session, and no stamp apart from the record id that all logs get.
     */
    private fun LogRecordData.assertEventShape() {
        assertEquals(SeverityNumber.INFO, severityNumber)
        assertEquals("INFO", severityText)
        assertNull(body)
        assertFalse(spanContext.isValid)
        assertEquals("state", attributes["emb.type"])
        assertEquals("process", attributes["emb.entity.type"])
        assertTrue(attributes[SEQ] is Long)
        assertTrue(attributes["log.record.uid"].toString().isNotEmpty())
        assertTrue(attributes.containsKey("log.record.uid"))
        assertFalse(attributes.containsKey("emb.session_part_id"))
        assertFalse(attributes.containsKey("emb.user_session_id"))
        assertFalse(attributes.containsKey(PACKED))
        assertTrue(checkNotNull(observedTimestamp) >= checkNotNull(timestamp))
    }

    private fun EmbraceActionInterface.reportTestState(value: String) {
        findDataSource<TestStateDataSource>().onStateChange(value, clock.now())
    }

    internal companion object {
        private const val VALUE = "emb.app.state.value."
        private const val CHANGE_EVENT = "emb.app.state.change"
        private const val SNAPSHOT_EVENT = "emb.app.state.snapshot"
        private const val MAX_EVENTS_ON_AN_EXPORTED_SPAN = 128

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
