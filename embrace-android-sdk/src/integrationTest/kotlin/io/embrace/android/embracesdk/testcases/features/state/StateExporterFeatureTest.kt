package io.embrace.android.embracesdk.testcases.features.state

import android.app.ApplicationExitInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.assertions.getLogsOfType
import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.TestAeiData
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateValue
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.fakes.config.FakeProjectConfig
import io.embrace.android.embracesdk.fakes.setupFakeAeiData
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.testframework.ConfigurableStateDataSource
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbracePreSdkStartInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.changesOf
import io.embrace.android.embracesdk.testframework.assertions.findChangeLog
import io.embrace.android.embracesdk.testframework.assertions.generatedIn
import io.embrace.android.embracesdk.testframework.assertions.journaledRemoteConfig
import io.embrace.android.embracesdk.testframework.assertions.sequence
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import io.opentelemetry.kotlin.semconv.LogAttributes
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager

/**
 * How state shows up for the processors and exporters an app registers when state changes are journaled, on the whole SDK.
 */
@RunWith(AndroidJUnit4::class)
internal class StateExporterFeatureTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(workersToFake = inlineWorkers).apply {
            inlineWorkers.forEach { getFakedWorkerExecutor(it).blockingMode = false }
            // each test says what the app has
            appExportsLogs = false
            appExportsSpans = false
        }
    }

    private val logExporter = FakeLogRecordExporter()
    private val spanExporter = FakeSpanExporter()
    private val spanProcessor = RecordingSpanProcessor()
    private val logProcessor = RecordingLogProcessor()
    private val placeholder = TestStateValue.SystemValue("placeholder")

    @Test
    fun `a log the app's exporter gets has one plain value per state and its change number as an integer`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession {
                    test.onStateChange(placeholder, clock.now())
                    embrace.logInfo("stamped")
                }
            },
            assertAction = {
                val exported = logExporter.exportedLogs.single { it.body == "stamped" }
                val changeNumber = getSingleSessionEnvelope().findChangeLog().changesOf("test").last().sequence()
                with(exported.attributes) {
                    assertEquals(placeholder.toString(), get(StateAttributes.VALUE_PREFIX + "test"))
                    assertEquals("system", get(StateAttributes.VALUE_TYPE_PREFIX + "test"))
                    assertEquals(changeNumber, get(StateAttributes.SEQUENCE))
                    assertTrue(containsKey(StateAttributes.VALUE_PREFIX + "network"))
                    assertFalse(containsKey(StateAttributes.VALUE_TYPE_PREFIX + "network"))
                    assertFalse(containsKey(StateAttributes.PACKED))
                    // v1's attribute for each state is gone, and the one for the foreground stays
                    assertTrue(keys.none { it.startsWith("emb.state.") })
                    assertTrue(containsKey("emb.state"))
                }
                // Embrace's copy has the packed form and none of the plain one
                val stored = getSingleLogEnvelope().data.logs.orEmpty().single { it.body == "stamped" }
                assertTrue(stored.attributes.orEmpty().none { it.key.orEmpty().startsWith(StateAttributes.VALUE_PREFIX) })
                assertEquals(changeNumber.toString(), stored.attribute(StateAttributes.SEQUENCE))
                assertTrue(stored.generatedIn("test"))
            },
        )
    }

    @Test
    fun `each change and each part's opening values reach the app's log exporter as events, and never embrace`() {
        var changedAtMs = 0L
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession {
                    clock.tick(50)
                    changedAtMs = clock.now() - 20
                    test.onStateChange("first", changedAtMs)
                    test.onStateChange("second", clock.now())
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val listed = part.findChangeLog().events.orEmpty()
                val events = logExporter.eventsNamed(StateAttributes.CHANGE_EVENT_NAME)

                // an event for each change the part lists, with the same numbers, and for no other
                val foregroundPartStart = checkNotNull(part.findChangeLog().startTimeNanos)
                val inPart = events.filter { checkNotNull(it.timestamp) >= foregroundPartStart }
                assertEquals(listed.map { it.sequence() }, inPart.map { it.attributes[StateAttributes.SEQUENCE] })

                val first = events.single { it.attributes[StateAttributes.NEW_VALUE] == "first" }
                assertEquals(changedAtMs * 1_000_000, first.timestamp)
                assertEquals(SeverityNumber.INFO, first.severityNumber)
                assertEquals("INFO", first.severityText)
                assertNull(first.body)
                with(first.attributes) {
                    assertEquals("state", get("emb.type"))
                    assertEquals("test", get(StateAttributes.STATE_NAME))
                    assertEquals("UNKNOWN", get(StateAttributes.PREVIOUS_VALUE))
                    assertEquals("process", get(StateAttributes.ENTITY_TYPE))
                    assertEquals(
                        part.findChangeLog().attribute(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER),
                        get(StateAttributes.ENTITY_ID),
                    )
                    assertTrue(containsKey(LogAttributes.LOG_RECORD_UID))
                    // the event carries the change alone: nothing of the session, and no stamp
                    assertFalse(containsKey(EmbSessionAttributes.EMB_SESSION_PART_ID))
                    assertFalse(containsKey(EmbSessionAttributes.EMB_USER_SESSION_ID))
                    assertFalse(containsKey("emb.state"))
                    assertTrue(keys.none { it.startsWith(StateAttributes.VALUE_PREFIX) })
                }
                assertEquals(
                    first.attributes[StateAttributes.ENTITY_ID],
                    first.resource.attributes[EmbSessionAttributes.EMB_PROCESS_IDENTIFIER],
                )

                // a part whose opening has values is announced with all of them
                val snapshots = logExporter.eventsNamed(StateAttributes.SNAPSHOT_EVENT_NAME)
                val opening = snapshots.single { it.timestamp == foregroundPartStart }
                assertEquals(
                    part.findChangeLog().attribute(StateAttributes.INITIAL_SEQUENCE),
                    opening.attributes[StateAttributes.SEQUENCE].toString(),
                )
                assertEquals("UNKNOWN", opening.attributes[StateAttributes.VALUE_PREFIX + "test"])

                // no log of Embrace's is among them
                val storedLogs = getLogEnvelopes(0).flatMap { it.data.logs.orEmpty() }
                assertTrue(storedLogs.none { it.attribute("emb.type") == "state" })
            },
        )
    }

    @Test
    fun `where values are shown a change's event lists each state's resulting value`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            setupAction = { stateRendering = "verbose" },
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession { test.onStateChange("first", clock.now()) }
            },
            assertAction = {
                val event = logExporter.eventsNamed(StateAttributes.CHANGE_EVENT_NAME)
                    .single { it.attributes[StateAttributes.NEW_VALUE] == "first" }
                assertEquals("first", event.attributes[StateAttributes.VALUE_PREFIX + "test"])
                assertTrue(event.attributes.containsKey(StateAttributes.VALUE_PREFIX + "network"))
            },
        )
    }

    @Test
    fun `an app that exports spans only sees state values on them and never bare numbers`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            preSdkStartAction = { embrace.addSpanExporter(spanExporter) },
            testCaseAction = { recordSpanAcrossAChange() },
            assertAction = {
                val (first, second) = changesOfTest()
                with(exportedSpan("across").attributes) {
                    assertEquals(first, get(StateAttributes.SEQUENCE))
                    assertEquals(second, get(StateAttributes.END_SEQUENCE))
                    assertEquals("first", get(StateAttributes.VALUE_PREFIX + "test"))
                    assertEquals("second", get(StateAttributes.END_VALUE_PREFIX + "test"))
                    assertTrue(containsKey(StateAttributes.VALUE_PREFIX + "network"))
                    assertFalse(containsKey(StateAttributes.END_VALUE_PREFIX + "network"))
                }
                // the values were only shown: Embrace's copy of the span has the two numbers alone
                val stored = getSingleSessionEnvelope().findSpansByName("across").single()
                assertEquals(
                    setOf(StateAttributes.SEQUENCE, StateAttributes.END_SEQUENCE),
                    stored.attributes.orEmpty().mapNotNull { it.key }.filter { it.startsWith(StateAttributes.STEM) }.toSet(),
                )
            },
        )
    }

    @Test
    fun `an app with a log receiver sees both numbers on a span but no values, unless it asks for them`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            preSdkStartAction = {
                embrace.addSpanExporter(spanExporter)
                embrace.addLogRecordExporter(logExporter)
            },
            testCaseAction = { recordSpanAcrossAChange() },
            assertAction = {
                val (first, second) = changesOfTest()
                assertEquals(
                    mapOf<String, Any>(StateAttributes.SEQUENCE to first, StateAttributes.END_SEQUENCE to second),
                    exportedSpan("across").attributes.filterKeys { it.startsWith(StateAttributes.STEM) },
                )
                // the events its log exporter gets are what resolve the two numbers
                val resolved = logExporter.eventsNamed(StateAttributes.CHANGE_EVENT_NAME)
                    .associate { it.attributes[StateAttributes.SEQUENCE] to it.attributes[StateAttributes.NEW_VALUE] }
                assertEquals("first", resolved[first])
                assertEquals("second", resolved[second])
            },
        )
    }

    @Test
    fun `a processor that retains its onStart span sees end values on it after the span finishes`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            setupAction = { stateRendering = "verbose" },
            preSdkStartAction = { embrace.addSpanProcessor(spanProcessor) },
            testCaseAction = { recordSpanAcrossAChange() },
            assertAction = {
                val kept = spanProcessor.handedAtStart.single { it.name == "across" }
                assertEquals("first", spanProcessor.shownAtStart.getValue("across")[StateAttributes.VALUE_PREFIX + "test"])
                assertFalse(spanProcessor.shownAtStart.getValue("across").containsKey(StateAttributes.END_VALUE_PREFIX + "test"))
                assertEquals("first", kept.attributes[StateAttributes.VALUE_PREFIX + "test"])
                assertEquals("second", kept.attributes[StateAttributes.END_VALUE_PREFIX + "test"])
                assertEquals("second", kept.toSpanData().attributes[StateAttributes.END_VALUE_PREFIX + "test"])
                assertEquals("second", spanProcessor.shownAtEnd.getValue("across")[StateAttributes.END_VALUE_PREFIX + "test"])
            },
        )
    }

    @Test
    fun `app processors cannot set keys in the sdk's state namespace on a span or on a log record`() {
        spanProcessor.onStartAction = { span -> writeEachWay(span) }
        spanProcessor.onEndingAction = { span -> writeEachWay(span) }
        logProcessor.onEmitAction = { record ->
            writeEachWay(record)
            record.removeAttribute(StateAttributes.SEQUENCE)
            record.setStringAttribute("own", "written")
        }
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            preSdkStartAction = {
                embrace.addSpanProcessor(spanProcessor)
                embrace.addSpanExporter(spanExporter)
                embrace.addLogRecordProcessor(logProcessor)
            },
            testCaseAction = {
                recordSpanAcrossAChange()
            },
            assertAction = {
                val (first, second) = changesOfTest()
                with(exportedSpan("across").attributes) {
                    assertEquals(first, get(StateAttributes.SEQUENCE))
                    assertEquals(second, get(StateAttributes.END_SEQUENCE))
                    assertTrue(keys.none { it.startsWith(FORGED) })
                    assertEquals("written", get("own"))
                }
                val stored = getSingleSessionEnvelope().findSpansByName("across").single()
                assertTrue(stored.attributes.orEmpty().none { it.key.orEmpty().startsWith(FORGED) })

                val record = logProcessor.records.single { it.body == "during" }
                with(record.attributes) {
                    assertEquals(first, get(StateAttributes.SEQUENCE))
                    assertEquals("first", get(StateAttributes.VALUE_PREFIX + "test"))
                    assertTrue(keys.none { it.startsWith(FORGED) })
                    assertEquals("written", get("own"))
                }
            },
        )
    }

    @Test
    fun `an app log that spoofs a crash or exit type still gets the normal stamp`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                val logger = embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger")
                recordSession {
                    test.onStateChange("first", clock.now())
                    listOf(EmbType.System.NativeCrash, EmbType.System.Exit).forEach { claimed ->
                        logger.emit(body = "claims-${claimed.value}", severityNumber = SeverityNumber.INFO) {
                            setStringAttribute(claimed.key, claimed.value)
                            setStringAttribute(StateAttributes.PACKED, "forged")
                        }
                    }
                }
            },
            assertAction = {
                val claims = listOf(EmbType.System.NativeCrash, EmbType.System.Exit).map { "claims-${it.value}" }
                claims.forEach { body ->
                    with(logExporter.exportedLogs.single { it.body == body }.attributes) {
                        assertEquals("first", get(StateAttributes.VALUE_PREFIX + "test"))
                        assertFalse(containsKey(StateAttributes.PACKED))
                    }
                }
                val stored = getLogEnvelopes(1).flatMap { it.data.logs.orEmpty() }.filter { it.body in claims }
                assertEquals(claims.size, stored.size)
                stored.forEach { log ->
                    assertTrue(checkNotNull(log.attribute(StateAttributes.PACKED)).contains("test=first"))
                }
            },
        )
    }

    @Test
    fun `the stamp that follows a change has it even while its write is held back, and its event waits for the write`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addLogRecordProcessor(logProcessor)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession {
                    val writer = testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker)
                    writer.blockingMode = true
                    test.onStateChange("held", clock.now())
                    embrace.logInfo("while held")
                    checkNotNull(embrace.startSpan("while-held")).stop()
                    // a log processor of the app's is told of an event as it is emitted
                    val eventsBeforeTheWrite = logProcessor.eventsWithNewValue("held")

                    writer.blockingMode = false
                    writer.runCurrentlyBlocked()
                    val eventsAfterTheWrite = logProcessor.eventsWithNewValue("held")
                    assertEquals(0 to 1, eventsBeforeTheWrite to eventsAfterTheWrite)
                }
            },
            assertAction = {
                val number = getSingleSessionEnvelope().findChangeLog().events.orEmpty()
                    .single { it.attribute(StateAttributes.NEW_VALUE) == "held" }.sequence()
                val log = logExporter.exportedLogs.single { it.body == "while held" }
                assertEquals("held", log.attributes[StateAttributes.VALUE_PREFIX + "test"])
                assertEquals(number, log.attributes[StateAttributes.SEQUENCE])
                assertEquals(number, exportedSpan("while-held").attributes[StateAttributes.SEQUENCE])
            },
        )
    }

    @Test
    fun `once a thousand events wait a further change gets no event but a count, and the numbers skip`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                val wide = addDataSource { args ->
                    ConfigurableStateDataSource(args, name = "wide", defaultValue = "start", maxTransitions = 5_000)
                }
                recordSession {
                    val writer = testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker)
                    writer.blockingMode = true
                    repeat(WAITING_LIMIT + LEFT_OUT) { index -> wide.onStateChange("value-$index", clock.now()) }
                    writer.blockingMode = false
                    writer.runCurrentlyBlocked()
                }
                // a further part delivers the count made in the one above
                recordSession()
            },
            assertAction = {
                val parts = getSessionEnvelopes(2)
                val listed = parts[0].findChangeLog().events.orEmpty().filter { it.name == "emb-state-wide" }
                assertEquals(WAITING_LIMIT + LEFT_OUT, listed.size)
                // the state's first value was a change of an earlier part, and is not one of these
                val replayed = logExporter.eventsNamed(StateAttributes.CHANGE_EVENT_NAME)
                    .filter { it.attributes[StateAttributes.STATE_NAME] == "wide" }
                    .map { it.attributes[StateAttributes.SEQUENCE] as Long }
                    .filter { it >= listed.first().sequence() }
                assertEquals(listed.take(WAITING_LIMIT).map { it.sequence() }, replayed)

                val counted = parts.mapNotNull {
                    it.findSpansByName("emb-session").single().attribute("emb.private.applied_limit.state_change_event.drop")
                }
                assertEquals(listOf(LEFT_OUT.toString()), counted)
            },
        )
    }

    @Test
    fun `without an app id, an app's exports show nothing of the journal`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(project = FakeProjectConfig(appId = null)),
            persistedRemoteConfig = journaledRemoteConfig(),
            setupAction = { getFakeErrorHandler().throwOnSdkError = false },
            preSdkStartAction = {
                embrace.addLogRecordExporter(logExporter)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                recordSession {
                    embrace.logInfo("exported")
                    checkNotNull(embrace.startSpan("exported")).stop()
                }
            },
            assertAction = {
                val everyKey = logExporter.exportedLogs.flatMap { it.attributes.keys } +
                    spanExporter.exportedSpans.flatMap { it.attributes.keys }
                assertTrue(logExporter.exportedLogs.any { it.body == "exported" })
                assertTrue(everyKey.none { it.startsWith(StateAttributes.STEM) })
                assertTrue(logExporter.exportedLogs.none { it.eventName.orEmpty().startsWith(StateAttributes.STEM) })
            },
        )
    }

    @Test
    fun `where values are shown a log the app's exporter gets still has a plain value per state`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            setupAction = { stateRendering = "verbose" },
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession {
                    test.onStateChange("first", clock.now())
                    embrace.logInfo("stamped")
                }
            },
            assertAction = {
                val changeNumber = getSingleSessionEnvelope().findChangeLog().changesOf("test").last().sequence()
                with(logExporter.exportedLogs.single { it.body == "stamped" }.attributes) {
                    assertEquals("first", get(StateAttributes.VALUE_PREFIX + "test"))
                    assertEquals(changeNumber, get(StateAttributes.SEQUENCE))
                    assertTrue(containsKey(StateAttributes.VALUE_PREFIX + "network"))
                    assertFalse(containsKey(StateAttributes.PACKED))
                }
            },
        )
    }

    @Test
    fun `the app's exporter is told that the screen's starting value is the sdk's own, by a log's attributes and by the change's event`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                // no activity has started yet, so the screen still has the value the sdk gave it
                embrace.logInfo("before any screen")
                recordSession()
            },
            assertAction = {
                with(logExporter.exportedLogs.single { it.body == "before any screen" }.attributes) {
                    assertEquals("Initializing", get(StateAttributes.VALUE_PREFIX + "screen-automatic"))
                    assertEquals("system", get(StateAttributes.VALUE_TYPE_PREFIX + "screen-automatic"))
                    assertFalse(containsKey(StateAttributes.VALUE_TYPE_PREFIX + "network"))
                    assertFalse(containsKey(StateAttributes.VALUE_TYPE_PREFIX + "power"))
                }
                val firstValues = logExporter.eventsNamed(StateAttributes.CHANGE_EVENT_NAME)
                    .groupBy { it.attributes[StateAttributes.STATE_NAME] }
                    .mapValues { (_, events) -> events.first().attributes }
                assertEquals("Initializing", firstValues.getValue("screen-automatic")[StateAttributes.NEW_VALUE])
                assertEquals("system", firstValues.getValue("screen-automatic")[StateAttributes.NEW_VALUE_TYPE])
                assertFalse(firstValues.getValue("network").containsKey(StateAttributes.NEW_VALUE_TYPE))
            },
        )
    }

    @Test
    fun `a timestamped log from the app records when the sdk handled it, and the app's value for that key stays out of embrace's copy`() {
        var handledAtMs = 0L
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                val logger = embrace.getOpenTelemetryKotlin().loggerProvider.getLogger(name = "app-logger")
                recordSession {
                    clock.tick(1_000)
                    handledAtMs = clock.now()
                    logger.emit(
                        body = "given-a-time",
                        timestamp = (handledAtMs - 400) * NANOS_IN_MILLI,
                        severityNumber = SeverityNumber.INFO,
                    ) {
                        setStringAttribute(StateAttributes.OBSERVED_TIME, "forged")
                    }
                    logger.emit(body = "given-no-time", severityNumber = SeverityNumber.INFO)
                }
            },
            assertAction = {
                val stored = getSingleLogEnvelope().data.logs.orEmpty()
                assertEquals(
                    (handledAtMs * NANOS_IN_MILLI).toString(),
                    stored.single { it.body == "given-a-time" }.attribute(StateAttributes.OBSERVED_TIME),
                )
                assertNull(stored.single { it.body == "given-no-time" }.attribute(StateAttributes.OBSERVED_TIME))
                // the record itself keeps what the app wrote there
                assertEquals(
                    "forged",
                    logExporter.exportedLogs.single { it.body == "given-a-time" }.attributes[StateAttributes.OBSERVED_TIME],
                )
            },
        )
    }

    @Test
    fun `the change log goes to embrace alone, and no span the app receives has more events than otel allows`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            preSdkStartAction = {
                embrace.addSpanProcessor(spanProcessor)
                embrace.addSpanExporter(spanExporter)
            },
            testCaseAction = {
                val wide = addDataSource { args ->
                    ConfigurableStateDataSource(args, name = "wide", defaultValue = "start", maxTransitions = 1_000)
                }
                recordSession {
                    repeat(MORE_THAN_A_SPAN_HOLDS) { index -> wide.onStateChange("value-$index", clock.now()) }
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().findChangeLog()
                assertTrue(checkNotNull(changeLog.events).size >= MORE_THAN_A_SPAN_HOLDS)

                val received = spanExporter.exportedSpans.map { it.name } + spanProcessor.handedAtStart.map { it.name } +
                    spanProcessor.shownAtEnd.keys
                assertTrue(received.isNotEmpty())
                assertFalse(received.contains(StateAttributes.CHANGE_LOG_SPAN_NAME))
                assertTrue(spanExporter.exportedSpans.all { it.events.size <= OTEL_EVENTS_PER_SPAN })
            },
        )
    }

    @Test
    fun `an app that receives spans only has no state events made for it, so none is ever counted as left out`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            preSdkStartAction = { embrace.addSpanExporter(spanExporter) },
            testCaseAction = {
                val wide = addDataSource { args ->
                    ConfigurableStateDataSource(args, name = "wide", defaultValue = "start", maxTransitions = 5_000)
                }
                recordSession {
                    // with a log receiver, this many changes behind a held write leave some events out
                    val writer = testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker)
                    writer.blockingMode = true
                    repeat(WAITING_LIMIT + LEFT_OUT) { index -> wide.onStateChange("value-$index", clock.now()) }
                    writer.blockingMode = false
                    writer.runCurrentlyBlocked()
                }
                recordSession()
            },
            assertAction = {
                val parts = getSessionEnvelopes(2)
                val listed = parts[0].findChangeLog().events.orEmpty().filter { it.name == "emb-state-wide" }
                assertEquals(WAITING_LIMIT + LEFT_OUT, listed.size)
                val counted = parts.mapNotNull {
                    it.findSpansByName("emb-session").single().attribute("emb.private.applied_limit.state_change_event.drop")
                }
                assertTrue(counted.isEmpty())
                assertTrue(spanExporter.exportedSpans.isNotEmpty())
            },
        )
    }

    @Config(shadows = [ShadowActivityManager::class])
    @Test
    fun `the record of an earlier process's exit has no state on it, for embrace or for the app's exporter`() {
        val earlierExit = TestAeiData(ApplicationExitInfo.REASON_CRASH, 1, "jvmCrash", "someJvmCrashDetails")
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            setupAction = { setupFakeAeiData(listOf(earlierExit.toAeiObject())) },
            preSdkStartAction = { embrace.addLogRecordExporter(logExporter) },
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession {
                    test.onStateChange("of-this-process", clock.now())
                    embrace.logInfo("stamped")
                }
            },
            assertAction = {
                val stored = getLogEnvelopes(2).flatMap { it.getLogsOfType(EmbType.System.Exit) }.single()
                assertTrue(stored.attributes.orEmpty().none { it.key.orEmpty().isStateKey() })

                val exported = logExporter.exportedLogs.single { it.attributes[EmbType.System.Exit.key] == EmbType.System.Exit.value }
                assertTrue(exported.attributes.keys.none { it.isStateKey() })

                // a log this process makes about itself, exported in the same launch, does have its values
                val own = logExporter.exportedLogs.single { it.body == "stamped" }
                assertEquals("of-this-process", own.attributes[StateAttributes.VALUE_PREFIX + "test"])
            },
        )
    }

    private fun String.isStateKey(): Boolean = startsWith(StateAttributes.STEM) || startsWith(StateAttributes.LEGACY_STEM)

    private fun EmbraceActionInterface.recordSpanAcrossAChange() {
        val test = findDataSource<TestStateDataSource>()
        recordSession {
            test.onStateChange("first", clock.now())
            clock.tick(5)
            val span = checkNotNull(embrace.startSpan("across"))
            clock.tick(5)
            embrace.logInfo("during")
            test.onStateChange("second", clock.now())
            clock.tick(5)
            span.stop()
        }
    }

    private fun io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface.changesOfTest(): List<Long> =
        getSingleSessionEnvelope().findChangeLog().events.orEmpty()
            .filter { it.name == "emb-state-test" }
            .map { it.sequence() }

    private fun exportedSpan(name: String): SpanData = spanExporter.exportedSpans.single { it.name == name }

    private fun FakeLogRecordExporter.eventsNamed(name: String): List<LogRecordData> =
        synchronized(this) { exportedLogs.filter { it.eventName == name } }

    private fun RecordingLogProcessor.eventsWithNewValue(value: String): Int = records.count {
        it.eventName == StateAttributes.CHANGE_EVENT_NAME && it.attributes[StateAttributes.NEW_VALUE] == value
    }

    private fun writeEachWay(target: AttributesMutator) {
        listOf(FORGED, StateAttributes.SEQUENCE, StateAttributes.END_SEQUENCE, StateAttributes.VALUE_PREFIX + "test").forEach { key ->
            target.setBooleanAttribute(key, true)
            target.setStringAttribute(key, "forged")
            target.setLongAttribute(key, -1L)
            target.setDoubleAttribute(key, -1.0)
            target.setBooleanListAttribute(key, listOf(true))
            target.setStringListAttribute(key, listOf("forged"))
            target.setLongListAttribute(key, listOf(-1L))
            target.setDoubleListAttribute(key, listOf(-1.0))
            target.setByteArrayAttribute(key, byteArrayOf(1))
            target.setAnyValueAttribute(key, AnyValue.StringValue("forged"))
        }
        target.setStringAttribute("own", "written")
    }

    private class RecordingSpanProcessor : SpanProcessor {
        var onStartAction: (ReadWriteSpan) -> Unit = {}
        var onEndingAction: (ReadWriteSpan) -> Unit = {}
        val handedAtStart = mutableListOf<ReadWriteSpan>()
        val shownAtStart = mutableMapOf<String, Map<String, Any>>()
        val shownAtEnd = mutableMapOf<String, Map<String, Any>>()

        override fun onStart(span: ReadWriteSpan, parentContext: Context) {
            handedAtStart.add(span)
            shownAtStart[span.name] = span.attributes.toMap()
            onStartAction(span)
        }

        override fun onEnding(span: ReadWriteSpan) = onEndingAction(span)

        override fun onEnd(span: ReadableSpan) {
            shownAtEnd[span.name] = span.attributes.toMap()
        }

        override fun isStartRequired(): Boolean = true
        override fun isEndRequired(): Boolean = true
        override fun isOnEndingRequired(): Boolean = true
        override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
        override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
    }

    private class RecordingLogProcessor : LogRecordProcessor {
        var onEmitAction: (ReadWriteLogRecord) -> Unit = {}
        val records = mutableListOf<ReadWriteLogRecord>()

        override fun onEmit(log: ReadWriteLogRecord, context: Context) {
            onEmitAction(log)
            records.add(log)
        }

        override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
        override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
    }

    private companion object {
        const val FORGED = StateAttributes.STEM + "forged"
        const val WAITING_LIMIT = 1_000
        const val LEFT_OUT = 5
        const val NANOS_IN_MILLI = 1_000_000L
        const val MORE_THAN_A_SPAN_HOLDS = 200
        const val OTEL_EVENTS_PER_SPAN = 128

        val inlineWorkers = listOf(
            Worker.Background.SessionPersistenceWorker,
            Worker.Background.StateReplayWorker,
            Worker.Background.NonIoRegWorker,
            Worker.Background.IoRegWorker,
        )
    }
}
