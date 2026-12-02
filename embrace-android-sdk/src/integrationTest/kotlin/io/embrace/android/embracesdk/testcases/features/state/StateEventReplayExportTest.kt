package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.state.StateAttributeKeys
import io.embrace.android.embracesdk.internal.state.capture.StateDeclaration
import io.embrace.android.embracesdk.internal.state.capture.StateUpdate
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.semconv.LogAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The log records state capture makes for an app's own log processors and exporters: one as a session part opens and one for
 * each change its change log lists.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateEventReplayExportTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(workersToFake = listOf(Worker.Background.NonIoRegWorker, Worker.Background.StateReplayWorker)).apply {
            getFakedWorkerExecutor(Worker.Background.NonIoRegWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = false
        }
    }

    private val appLogs = RecordingAppLogExporter()
    private val processed = CopyOnWriteArrayList<Pair<String?, Map<String, Any>>>()
    private val appProcessor = FakeLogRecordProcessor { log -> processed.add(log.eventName to log.attributes.toMap()) }

    @Test
    fun `the opening and every listed change reach the app's processor and exporter with each field, and never Embrace`() {
        var expectedEvents = 0
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            preSdkStartAction = {
                embrace.addLogRecordExporter(appLogs)
                embrace.addLogRecordProcessor(appProcessor)
            },
            testCaseAction = {
                recordSession {
                    reportTest(PLACEHOLDER)
                    reportTest("ready")
                    val checkout = declareCheckout()
                    eventBus.emit(
                        StateUpdate.KEY,
                        StateUpdate(checkout, "cart", false, clock.tick(10), mapOf("step" to "2", "emb.type" to "own"), 0),
                    )
                    embrace.logInfo("marker")
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val listed = session.listedChanges()
                expectedEvents = listed.size + 1
                val events = appLogs.await(expectedEvents) { it.isStateEvent() }
                val processId = checkNotNull(session.findSessionPartSpan().attributes.payloadAttribute(PROCESS_ID))

                events.forEach { it.assertCommonEventFields(processId) }
                assertSnapshotMatchesOpening(events.first(), session)

                val changes = events.drop(1)
                assertTrue(changes.all { it.eventName == StateAttributeKeys.CHANGE_EVENT_NAME })
                assertEquals(listed.map { it.attributes.payloadAttribute(StateAttributeKeys.SEQ)?.toLong() }, changes.map { it.seq() })
                // the change log lists no previous values, so they are worked out from its opening values and earlier changes
                val current = session.openingValues().toMutableMap()
                listed.zip(changes).forEach { (change, event) ->
                    val name = checkNotNull(change.name).removePrefix(StateAttributeKeys.CHANGE_LOG_EVENT_PREFIX)
                    assertEquals(change.timestampNanos, event.timestamp)
                    assertEquals(name, event.text(StateAttributeKeys.NAME))
                    listOf(StateAttributeKeys.NEW_VALUE, StateAttributeKeys.NEW_VALUE_TYPE).forEach {
                        assertEquals(it, change.attributes.payloadAttribute(it), event.text(it))
                    }
                    val previous = current[name]
                    assertEquals(previous?.first, event.text(StateAttributeKeys.PREVIOUS_VALUE))
                    assertEquals(previous?.second, event.text(StateAttributeKeys.PREVIOUS_VALUE_TYPE))
                    current[name] = change.attributes.payloadAttribute(StateAttributeKeys.NEW_VALUE) to
                        change.attributes.payloadAttribute(StateAttributeKeys.NEW_VALUE_TYPE)
                    // with logs received by the app the rendering defaults to association, which leaves values off a change
                    assertEquals(emptyList<String>(), event.attributes.keys.filter { it.startsWith(StateAttributeKeys.VALUE_PREFIX) })
                }

                val toPlaceholder = changes.single { it.text(StateAttributeKeys.NEW_VALUE) == PLACEHOLDER.toString() }
                assertEquals(StateAttributeKeys.SYSTEM_VALUE_TYPE, toPlaceholder.text(StateAttributeKeys.NEW_VALUE_TYPE))
                val toReady = changes.single { it.text(StateAttributeKeys.NEW_VALUE) == "ready" }
                assertEquals(PLACEHOLDER.toString(), toReady.text(StateAttributeKeys.PREVIOUS_VALUE))
                assertEquals(StateAttributeKeys.SYSTEM_VALUE_TYPE, toReady.text(StateAttributeKeys.PREVIOUS_VALUE_TYPE))
                assertNull(toReady.text(StateAttributeKeys.NEW_VALUE_TYPE))

                // a state's first change has no previous value, and its own attributes give way to the SDK's on a shared key
                val toCart = changes.single { it.text(StateAttributeKeys.NAME) == CHECKOUT_STATE }
                assertNull(toCart.text(StateAttributeKeys.PREVIOUS_VALUE))
                assertEquals("2", toCart.text("step"))
                assertEquals(StateAttributeKeys.TELEMETRY_TYPE_STATE, toCart.text("emb.type"))
                val listedCart = listed.single { it.name == StateAttributeKeys.CHANGE_LOG_EVENT_PREFIX + CHECKOUT_STATE }
                assertEquals("own", listedCart.attributes.payloadAttribute("emb.type"))

                val processedEvents = processed.filter { it.first?.startsWith(STATE_EVENT_PREFIX) == true }
                assertEquals(events.map { it.eventName }, processedEvents.map { it.first })
                assertEquals(
                    events.map { it.attributes[StateAttributeKeys.SEQ] },
                    processedEvents.map { it.second[StateAttributeKeys.SEQ] },
                )

                assertNoStateEventIn(getSingleLogEnvelope(), session)
            },
            otelExportAssertion = {
                // records are converted for a Java exporter, which could lose the event name
                awaitLogs(expectedEvents) { it.eventName?.startsWith(STATE_EVENT_PREFIX) == true }
            },
        )
    }

    @Test
    fun `the snapshot event is timed at the start of its part`() {
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                recordSession { reportTest("any") }
            },
            assertAction = {
                val partStart = getSingleSessionEnvelope().findSessionPartSpan().startTimeNanos
                val snapshot = appLogs.await(1) { it.eventName == StateAttributeKeys.SNAPSHOT_EVENT_NAME }.single()
                assertEquals(partStart, snapshot.timestamp)
            },
        )
    }

    @Test
    fun `a verbose change event lists the values that hold once the change is made`() {
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            setupAction = { stateRenderingSetting = "verbose" },
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                recordSession {
                    reportTest("first")
                    reportTest("second")
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val listed = session.listedChanges()
                val events = appLogs.await(listed.size + 1) { it.isStateEvent() }
                val snapshotKeys = events.first().attributes.keys.filter { it.startsWith(StateAttributeKeys.VALUE_PREFIX) }
                assertTrue(snapshotKeys.isNotEmpty())

                events.drop(1).forEach { event ->
                    val name = checkNotNull(event.text(StateAttributeKeys.NAME))
                    assertEquals(event.text(StateAttributeKeys.NEW_VALUE), event.text(StateAttributeKeys.VALUE_PREFIX + name))
                    val valueKeys = event.attributes.keys.filter { it.startsWith(StateAttributeKeys.VALUE_PREFIX) }
                    assertTrue("$valueKeys lacks one of $snapshotKeys", valueKeys.containsAll(snapshotKeys))
                }
                val second = events.single { it.text(StateAttributeKeys.NEW_VALUE) == "second" }
                assertEquals("first", second.text(StateAttributeKeys.PREVIOUS_VALUE))
            },
        )
    }

    @Test
    fun `a change event past a thousand queued events is dropped and counted, yet stays in the change log`() {
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            setupAction = { getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = true },
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                recordSession {
                    val bulk = StateDeclaration(BULK_STATE, BULK_CHANGES, emptyList())
                    eventBus.emit(StateDeclaration.KEY, bulk)
                    repeat(BULK_CHANGES) { index ->
                        eventBus.emit(StateUpdate.KEY, StateUpdate(bulk, "value-$index", false, clock.tick(1), emptyMap(), 0))
                    }
                }
                // nothing has been emitted while the worker held its drain, so every event waited
                testRule.setup.getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = false
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val listed = session.listedChanges()
                assertEquals(BULK_CHANGES, listed.count { it.name == StateAttributeKeys.CHANGE_LOG_EVENT_PREFIX + BULK_STATE })

                val events = appLogs.await(MAX_WAITING_EVENTS) { it.isStateEvent() }
                assertEquals(StateAttributeKeys.SNAPSHOT_EVENT_NAME, events.first().eventName)
                val listedSeqs = listed.map { checkNotNull(it.attributes.payloadAttribute(StateAttributeKeys.SEQ)).toLong() }
                assertEquals(listedSeqs.take(MAX_WAITING_EVENTS - 1), events.drop(1).map { it.seq() })

                val leftOut = listed.size + 1 - MAX_WAITING_EVENTS
                assertTrue(leftOut > 0)
                val count = session.findSessionPartSpan().attributes.payloadAttribute(CHANGE_EVENT_DROP_COUNT)
                assertEquals(leftOut.toString(), count)
                val changeLog = session.findSpanByName(StateAttributeKeys.CHANGE_LOG_SPAN_NAME)
                assertNull(changeLog.attributes.payloadAttribute(CHANGE_EVENT_DROP_COUNT))
            },
        )
    }

    @Test
    fun `the Resource carries the SDK's process identifier over the app's own value, as the events' entity does`() {
        val appSpans = RecordingAppSpanExporter()
        testRule.runTest(
            persistedRemoteConfig = v2OnRemoteConfig(),
            preSdkStartAction = {
                embrace.setResourceAttribute(PROCESS_ID, "app-chosen")
                embrace.addLogRecordExporter(appLogs)
                embrace.addSpanExporter(appSpans)
            },
            testCaseAction = {
                recordSession {
                    reportTest("any")
                    embrace.startSpan("work").stop()
                }
            },
            assertAction = {
                val session = getSingleSessionEnvelope()
                val processId = checkNotNull(session.findSessionPartSpan().attributes.payloadAttribute(PROCESS_ID))
                assertFalse(processId == "app-chosen")

                val event = appLogs.await(1) { it.eventName == StateAttributeKeys.SNAPSHOT_EVENT_NAME }.single()
                assertEquals(processId, event.resource.attributes[PROCESS_ID])
                assertEquals(processId, event.text(StateAttributeKeys.ENTITY_ID))
                // emitted through the SDK's own logger, so the scope is the SDK's, as on every log it makes
                assertEquals(testRule.services.otelSdkConfig.sdkName, event.instrumentationScopeInfo.name)
                assertEquals(processId, appSpans.awaitSpan("work").resource.attributes[PROCESS_ID])
            },
        )
    }

    private fun EmbraceActionInterface.reportTest(value: Any) {
        findDataSource<TestStateDataSource>().onStateChange(value, clock.tick(10))
    }

    private fun EmbraceActionInterface.declareCheckout(): StateDeclaration =
        StateDeclaration(CHECKOUT_STATE, 100, listOf("step", "emb.type")).also { eventBus.emit(StateDeclaration.KEY, it) }

    private fun LogRecordData.isStateEvent(): Boolean = eventName?.startsWith(STATE_EVENT_PREFIX) == true

    private fun LogRecordData.text(key: String): String? = attributes[key]?.toString()

    private fun LogRecordData.seq(): Long = attributes[StateAttributeKeys.SEQ] as Long

    private fun LogRecordData.assertCommonEventFields(processId: String) {
        assertEquals(SeverityNumber.INFO, severityNumber)
        assertEquals("INFO", severityText)
        assertNull(body)
        assertFalse(spanContext.isValid)
        assertTrue((observedTimestamp ?: 0) > 0)
        assertEquals(StateAttributeKeys.TELEMETRY_TYPE_STATE, text("emb.type"))
        assertNotNull(text(LogAttributes.LOG_RECORD_UID))
        assertTrue(attributes[StateAttributeKeys.SEQ] is Long)
        assertEquals(StateAttributeKeys.ENTITY_TYPE_PROCESS, text(StateAttributeKeys.ENTITY_TYPE))
        assertEquals(processId, text(StateAttributeKeys.ENTITY_ID))
        assertEquals(processId, resource.attributes[PROCESS_ID])
        listOf(EmbSessionAttributes.EMB_SESSION_PART_ID, EmbSessionAttributes.EMB_USER_SESSION_ID, StateAttributeKeys.PACKED).forEach {
            assertFalse(it, attributes.containsKey(it))
        }
    }

    private fun assertSnapshotMatchesOpening(snapshot: LogRecordData, session: Envelope<SessionPartPayload>) {
        assertEquals(StateAttributeKeys.SNAPSHOT_EVENT_NAME, snapshot.eventName)
        val changeLog = session.findSpanByName(StateAttributeKeys.CHANGE_LOG_SPAN_NAME)
        assertEquals(changeLog.attributes.payloadAttribute(StateAttributeKeys.INITIAL_SEQ)?.toLong(), snapshot.seq())

        val opening = changeLog.attributes.orEmpty().mapNotNull { attribute ->
            val key = checkNotNull(attribute.key)
            when {
                key.startsWith(StateAttributeKeys.INITIAL_VALUE_TYPE_PREFIX) ->
                    StateAttributeKeys.VALUE_TYPE_PREFIX + key.removePrefix(StateAttributeKeys.INITIAL_VALUE_TYPE_PREFIX) to attribute.data
                key.startsWith(StateAttributeKeys.INITIAL_VALUE_PREFIX) ->
                    StateAttributeKeys.VALUE_PREFIX + key.removePrefix(StateAttributeKeys.INITIAL_VALUE_PREFIX) to attribute.data
                else -> null
            }
        }.toMap()
        assertTrue(opening.isNotEmpty())
        val values = snapshot.attributes.filterKeys {
            it.startsWith(StateAttributeKeys.VALUE_PREFIX) || it.startsWith(StateAttributeKeys.VALUE_TYPE_PREFIX)
        }
        assertEquals(opening, values.mapValues { it.value.toString() })
    }

    /**
     * Each state's value and value type as the part's change log opens.
     */
    private fun Envelope<SessionPartPayload>.openingValues(): Map<String, Pair<String?, String?>> {
        val attributes = findSpanByName(StateAttributeKeys.CHANGE_LOG_SPAN_NAME).attributes
        return attributes.orEmpty().mapNotNull { it.key }
            .filter { it.startsWith(StateAttributeKeys.INITIAL_VALUE_PREFIX) }
            .associate { key ->
                val name = key.removePrefix(StateAttributeKeys.INITIAL_VALUE_PREFIX)
                val type = attributes.payloadAttribute(StateAttributeKeys.INITIAL_VALUE_TYPE_PREFIX + name)
                name to (attributes.payloadAttribute(key) to type)
            }
    }

    private fun assertNoStateEventIn(logs: Envelope<LogPayload>, session: Envelope<SessionPartPayload>) {
        val stored = checkNotNull(logs.data.logs)
        assertEquals(listOf("marker"), stored.map { it.body })
        assertTrue(stored.none { it.attributes.payloadAttribute("emb.type") == StateAttributeKeys.TELEMETRY_TYPE_STATE })
        val spanNames = session.data.spans.orEmpty().map { it.name }
        assertTrue(spanNames.none { it == StateAttributeKeys.CHANGE_EVENT_NAME || it == StateAttributeKeys.SNAPSHOT_EVENT_NAME })
    }

    private companion object {
        const val STATE_EVENT_PREFIX = "emb.app.state."
        const val PROCESS_ID = EmbSessionAttributes.EMB_PROCESS_IDENTIFIER
        const val CHECKOUT_STATE = "checkout"
        const val BULK_STATE = "bulk"
        const val BULK_CHANGES = 1100
        const val MAX_WAITING_EVENTS = 1000
        const val CHANGE_EVENT_DROP_COUNT = "emb.private.applied_limit.state_change_event.drop"
        val PLACEHOLDER = TestStateValue.SystemValue("placeholder")
    }
}
