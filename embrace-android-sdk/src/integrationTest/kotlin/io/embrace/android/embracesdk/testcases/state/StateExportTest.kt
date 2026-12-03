package io.embrace.android.embracesdk.testcases.state

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.assertions.returnIfConditionMet
import io.embrace.android.embracesdk.assertions.waitUntilConditionMet
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.WideLimitStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.findChangeLog
import io.embrace.android.embracesdk.testframework.assertions.listedValuesOf
import io.embrace.android.embracesdk.testframework.assertions.packedValues
import io.embrace.android.embracesdk.testframework.assertions.stateRecorderRemoteConfig
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.tracing.data.SpanData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * What an app's own log and span exporters are given of state.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateExportTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(
            workersToFake = listOf(Worker.Background.SessionPersistenceWorker, Worker.Background.StateReplayWorker),
        ).apply {
            getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = false
            getFakedWorkerExecutor(Worker.Background.StateReplayWorker).blockingMode = false
        }
    }

    private lateinit var appLogs: FakeLogRecordExporter
    private lateinit var appSpans: FakeSpanExporter

    @Before
    fun setUp() {
        appLogs = FakeLogRecordExporter()
        appSpans = FakeSpanExporter()
    }

    @Test
    fun `exported logs carry per-state attributes and no packed attribute`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                embrace.logInfo("before-any-screen")
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    embrace.logInfo("after-a")
                }
            },
            assertAction = {
                val early = exportedLog("before-any-screen").attributes
                assertEquals("Initializing", early["emb.app.state.value.screen-automatic"])
                assertEquals("system", early["emb.app.state.value_type.screen-automatic"])
                assertFalse(early.containsKey("emb.app.state.value_type.network"))

                val exported = exportedLog("after-a").attributes
                val sent = getSingleLogEnvelope().getLastLog()
                assertEquals("a", exported["emb.app.state.value.test"])
                // each reader gets the same values under the same number, as a whole number here and as text there
                assertEquals(checkNotNull(sent.attribute("emb.app.state.seq")).toLong(), exported["emb.app.state.seq"])
                assertEquals(
                    sent.packedValues(),
                    exported.filterKeys { it.startsWith(VALUE_PREFIX) }.mapKeys { it.key.removePrefix(VALUE_PREFIX) },
                )
                assertFalse(exported.containsKey("emb.app.state.packed"))
                assertTrue(exported.keys.none { it.startsWith("emb.state.") })
                assertTrue(checkNotNull(sent.attributes).none { it.key.orEmpty().startsWith(VALUE_PREFIX) })
            },
        )
    }

    @Test
    fun `resource process identifier cannot be overridden by the app`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            preSdkStartAction = {
                embrace.setResourceAttribute("emb.process_identifier", "spoofed")
                embrace.addLogRecordExporter(appLogs)
            },
            testCaseAction = {
                recordSession {
                    embrace.logInfo("a-log")
                }
            },
            assertAction = {
                val processIdentifier = getSingleSessionEnvelope().findSessionPartSpan().attribute("emb.process_identifier")
                assertEquals(processIdentifier, exportedLog("a-log").resource.attributes["emb.process_identifier"])
            },
        )
    }

    @Test
    fun `log exporter receives change and snapshot event records`() {
        var changedAt = 0L
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                recordSession {
                    changedAt = clock.now()
                    clock.tick(100)
                    findDataSource<TestStateDataSource>().onStateChange("a", changedAt)
                    findDataSource<TestStateDataSource>().onStateChange("b", clock.now())
                    // the events reach the app while the part is still in progress
                    awaitEvents(CHANGE_EVENT) { it.attributes["emb.app.state.name"] == "test" && it.attributes[NEW_VALUE] == "b" }
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val session = envelope.findSessionPartSpan()
                val changeLog = envelope.findChangeLog()

                val changes = events(CHANGE_EVENT).filter { it.attributes["emb.app.state.name"] == "test" }
                assertEquals(changeLog.listedValuesOf("test"), changes.map { it.attributes[NEW_VALUE] })
                with(changes.first()) {
                    assertNull(body)
                    assertEquals(changedAt.millisToNanos(), timestamp)
                    assertEquals("state", attributes["emb.type"])
                    assertEquals("UNKNOWN", attributes["emb.app.state.previous_value"])
                    assertEquals("process", attributes["emb.entity.type"])
                    assertEquals(session.attribute("emb.process_identifier"), attributes["emb.entity.id"])
                    assertTrue(attributes["emb.app.state.seq"] is Long)
                    // an event is tied to the process and to nothing narrower, and says nothing of the other states
                    assertFalse(attributes.containsKey("emb.session_part_id"))
                    assertFalse(attributes.containsKey("emb.user_session_id"))
                    assertTrue(attributes.keys.none { it.startsWith(VALUE_PREFIX) })
                }

                val snapshot = events(SNAPSHOT_EVENT).single()
                assertEquals(session.startTimeNanos, snapshot.timestamp)
                assertEquals(changeLog.attribute("emb.app.state.initial_seq")?.toLong(), snapshot.attributes["emb.app.state.seq"])
                assertEquals("UNKNOWN", snapshot.attributes["emb.app.state.value.test"])
                assertEquals("start", snapshot.attributes["emb.app.state.value.test-wide"])
                assertFalse(snapshot.attributes.containsKey("emb.session_part_id"))

                // every listed change of every state was sent, and no change that is not listed
                assertEquals(checkNotNull(changeLog.events).size, events(CHANGE_EVENT).size)
            },
        )
    }

    @Test
    fun `verbose rendering exports full values on change events and spans`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(appStateRendering = "verbose")),
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            preSdkStartAction = {
                embrace.addLogRecordExporter(appLogs)
                embrace.addSpanExporter(appSpans)
            },
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    val span = checkNotNull(embrace.startSpan("across-a-change"))
                    findDataSource<WideLimitStateDataSource>().onStateChange("b", clock.now())
                    span.stop()
                    embrace.logInfo("where-values-are-asked-for")
                    awaitEvents(CHANGE_EVENT) { it.attributes["emb.app.state.name"] == "test-wide" }
                }
            },
            assertAction = {
                // a log carries each state's value whichever rendering the app asks for
                assertEquals("b", exportedLog("where-values-are-asked-for").attributes["emb.app.state.value.test-wide"])
                // exported state attributes are scalars only
                (appLogs.exportedLogs.toList().map { it.attributes } + appSpans.exportedSpans.toList().map { it.attributes })
                    .flatMap { attributes -> attributes.filterKeys { it.startsWith("emb.app.state.") }.values }
                    .forEach { assertTrue(it.toString(), it is String || it is Long || it is Boolean) }

                val change = events(CHANGE_EVENT).last { it.attributes["emb.app.state.name"] == "test-wide" }
                assertEquals("b", change.attributes["emb.app.state.value.test-wide"])
                assertEquals("a", change.attributes["emb.app.state.value.test"])

                val exported = exportedSpan("across-a-change").attributes
                assertEquals("a", exported["emb.app.state.value.test"])
                assertEquals("start", exported["emb.app.state.value.test-wide"])
                assertEquals("b", exported["emb.app.state.end_value.test-wide"])
                // only what differed at the end is given again
                assertFalse(exported.containsKey("emb.app.state.end_value.test"))
                assertTrue(exported["emb.app.state.seq"] is Long)
                assertTrue(exported["emb.app.state.end_seq"] is Long)

                // the values are for the app alone: the span Embrace is sent carries the two numbers
                val sent = getSingleSessionEnvelope().findSpanByName("across-a-change")
                assertEquals(exported["emb.app.state.seq"].toString(), sent.attribute("emb.app.state.seq"))
                assertEquals(exported["emb.app.state.end_seq"].toString(), sent.attribute("emb.app.state.end_seq"))
                assertTrue(checkNotNull(sent.attributes).none { it.key.orEmpty().contains("value.") })
            },
        )
    }

    @Test
    fun `association rendering exports only sequence numbers on spans`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            preSdkStartAction = {
                embrace.addLogRecordExporter(appLogs)
                embrace.addSpanExporter(appSpans)
            },
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    val span = checkNotNull(embrace.startSpan("across-a-change"))
                    findDataSource<WideLimitStateDataSource>().onStateChange("b", clock.now())
                    span.stop()
                }
            },
            assertAction = {
                val exported = exportedSpan("across-a-change").attributes
                assertTrue(exported["emb.app.state.seq"] is Long)
                assertEquals((exported["emb.app.state.seq"] as Long) + 1, exported["emb.app.state.end_seq"])
                assertTrue(exported.keys.none { it.contains("value.") })
                // the span that lists the changes is Embrace's alone
                assertTrue(appSpans.exportedSpans.none { it.name == "emb-states" })
                assertTrue(appSpans.exportedSpans.all { it.events.size <= MAX_EXPORTED_SPAN_EVENTS })
            },
        )
    }

    @Test
    fun `span-only exporter defaults to verbose rendering without event records`() {
        testRule.runTest(
            appExportsLogs = false,
            appExportsSpans = false,
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            preSdkStartAction = { embrace.addSpanExporter(appSpans) },
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    val span = checkNotNull(embrace.startSpan("across-a-change"))
                    findDataSource<WideLimitStateDataSource>().onStateChange("b", clock.now())
                    span.stop()
                    embrace.logInfo("no-one-receives-this")
                }
            },
            assertAction = {
                val exported = exportedSpan("across-a-change").attributes
                assertEquals("a", exported["emb.app.state.value.test"])
                assertEquals("b", exported["emb.app.state.end_value.test-wide"])

                // event records are log records, so a span exporter never receives them
                assertTrue(appSpans.exportedSpans.none { it.name.startsWith("emb.app.state.") })
                assertEquals("a", getSingleLogEnvelope().getLastLog().packedValues()["test"])
            },
        )
    }

    @Test
    fun `declared keys that the sdk also writes carry the sdk's values when exported and the state's in the payload`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                recordSession {
                    val wide = findDataSource<WideLimitStateDataSource>()
                    wide.onStateChange("b", clock.now(), WideLimitStateDataSource.ATTRIBUTE_KEYS.associateWith { "declared-$it" })
                    awaitEvents(CHANGE_EVENT) { it.attributes["emb.app.state.name"] == "test-wide" && it.attributes[NEW_VALUE] == "b" }
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val listed = checkNotNull(envelope.findChangeLog().events).last { it.name == "emb-state-test-wide" }
                WideLimitStateDataSource.SDK_WRITTEN_KEYS.forEach { key ->
                    assertEquals("declared-$key", listed.attribute(key))
                }

                val exported = events(CHANGE_EVENT).single { it.attributes["emb.app.state.name"] == "test-wide" }.attributes
                assertEquals("state", exported["emb.type"])
                assertEquals("process", exported["emb.entity.type"])
                assertEquals(envelope.findSessionPartSpan().attribute("emb.process_identifier"), exported["emb.entity.id"])
                val recordId = exported["log.record.uid"] as String
                assertTrue(recordId.isNotEmpty())
                assertFalse(recordId.startsWith("declared-"))
                // a key the SDK does not write itself arrives as the state gave it
                assertEquals("declared-wide.key5", exported["wide.key5"])
            },
        )
    }

    @Test
    fun `snapshot record exported late still carries the number its part opened at`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                val replay = testRule.setup.getFakedWorkerExecutor(Worker.Background.StateReplayWorker)
                replay.blockingMode = true
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    findDataSource<TestStateDataSource>().onStateChange("b", clock.now())
                    // nothing was exported while the part's first changes were made
                    assertTrue(events(SNAPSHOT_EVENT).isEmpty())
                    replay.runCurrentlyBlocked()
                    replay.blockingMode = false
                    awaitEvents(CHANGE_EVENT) { it.attributes[NEW_VALUE] == "b" }
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().findChangeLog()
                val snapshot = events(SNAPSHOT_EVENT).single()
                assertEquals(changeLog.attribute("emb.app.state.initial_seq")?.toLong(), snapshot.attributes["emb.app.state.seq"])
                // and the values the part opened with, not the ones held by the time it was exported
                assertEquals("UNKNOWN", snapshot.attributes["emb.app.state.value.test"])
            },
        )
    }

    @Test
    fun `stalled disk writes delay exported change records but not stamps or span links`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            preSdkStartAction = {
                embrace.addLogRecordExporter(appLogs)
                embrace.addSpanExporter(appSpans)
            },
            testCaseAction = {
                recordSession {
                    val writes = testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker)
                    writes.blockingMode = true
                    findDataSource<TestStateDataSource>().onStateChange("held", clock.now())
                    embrace.logInfo("while-held")
                    checkNotNull(embrace.startSpan("while-held")).stop()

                    assertEquals("held", exportedLog("while-held").attributes["emb.app.state.value.test"])
                    val number = exportedLog("while-held").attributes["emb.app.state.seq"]
                    assertEquals(number, exportedSpan("while-held").attributes["emb.app.state.seq"])
                    // nothing tells the app of a change that is not yet on the device
                    assertTrue(events(CHANGE_EVENT).none { it.attributes[NEW_VALUE] == "held" })

                    writes.runCurrentlyBlocked()
                    writes.blockingMode = false
                    awaitEvents(CHANGE_EVENT) { it.attributes[NEW_VALUE] == "held" }
                    assertEquals(number, events(CHANGE_EVENT).single { it.attributes[NEW_VALUE] == "held" }.attributes["emb.app.state.seq"])
                }
            },
        )
    }

    @Test
    fun `replay queue overflow drops exported change records but not journaled changes`() {
        testRule.runTest(
            persistedRemoteConfig = stateRecorderRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(appLogs) },
            testCaseAction = {
                recordSession {
                    val replay = testRule.setup.getFakedWorkerExecutor(Worker.Background.StateReplayWorker)
                    replay.blockingMode = true
                    val wide = findDataSource<WideLimitStateDataSource>()
                    repeat(CHANGES_PAST_WAITING) { wide.onStateChange("v${it + 1}", clock.now()) }
                    replay.runCurrentlyBlocked()
                    replay.blockingMode = false
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.findChangeLog()
                val sentToApp = events(CHANGE_EVENT).count { it.attributes["emb.app.state.name"] == "test-wide" }

                assertEquals(CHANGES_PAST_WAITING, changeLog.listedValuesOf("test-wide").size)
                assertEquals(MAX_WAITING_RECORDS, sentToApp)
                // the earliest records were exported, and the dropped ones show up in internal telemetry
                assertEquals(
                    (1..sentToApp).map { "v$it" },
                    events(CHANGE_EVENT).filter { it.attributes["emb.app.state.name"] == "test-wide" }.map { it.attributes[NEW_VALUE] },
                )
                assertEquals(
                    (CHANGES_PAST_WAITING - sentToApp).toString(),
                    envelope.findSessionPartSpan().attribute("emb.private.applied_limit.state_change_event.drop"),
                )
            },
        )
    }

    /**
     * The one log with [body] that the app's exporter was handed, once the hand-over, which is made on a thread of its
     * own, has happened.
     */
    private fun exportedLog(body: String): LogRecordData = returnIfConditionMet(
        desiredValueSupplier = { appLogs.exportedLogs.toList().single { it.body == body } },
        waitTimeMs = WAIT_MS,
        dataProvider = { appLogs.exportedLogs.toList() },
        condition = { logs -> logs.any { it.body == body } },
    )

    private fun exportedSpan(name: String): SpanData = returnIfConditionMet(
        desiredValueSupplier = { appSpans.exportedSpans.toList().single { it.name == name } },
        waitTimeMs = WAIT_MS,
        dataProvider = { appSpans.exportedSpans.toList() },
        condition = { spans -> spans.any { it.name == name } },
    )

    private fun events(name: String): List<LogRecordData> = appLogs.exportedLogs.toList().filter { it.eventName == name }

    private fun awaitEvents(name: String, predicate: (LogRecordData) -> Boolean) = waitUntilConditionMet(
        waitTimeMs = WAIT_MS,
        dataProvider = { events(name).toList() },
        condition = { it.any(predicate) },
    )

    private companion object {
        const val CHANGE_EVENT = "emb.app.state.change"
        const val SNAPSHOT_EVENT = "emb.app.state.snapshot"
        const val NEW_VALUE = "emb.app.state.new_value"
        const val VALUE_PREFIX = "emb.app.state.value."
        const val MAX_EXPORTED_SPAN_EVENTS = 128
        const val CHANGES_PAST_WAITING = 1_200
        const val MAX_WAITING_RECORDS = 1_000
        const val WAIT_MS = 5_000
    }
}
