package io.embrace.android.embracesdk.testcases.features.appstate

import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectivityStatus
import io.embrace.android.embracesdk.internal.state.AppStateKeys
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.opentelemetry.api.common.AttributeKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What an app's own span and log exporters receive of recorded state, as opposed to what Embrace's payload does.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStateExportTest(private val otelSdkMode: OtelSdkMode) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) { appStateSetup() }

    private val verboseConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(appStateRendering = "verbose"))

    @Test
    fun `logs given to the app have one attribute per state and never the packed stamp when the app receives logs`() {
        assumeRecordedState(otelSdkMode)
        var stampedStates: Map<String, Pair<String, Boolean>> = emptyMap()
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("current", clock.now())
                    embrace.logInfo("exported log")
                }
            },
            assertAction = {
                val log = getDeliveredLogs(1) { it.body == "exported log" }.single()
                stampedStates = unpack(checkNotNull(log.attr(AppStateKeys.PACKED)))
            },
            otelExportAssertion = {
                val log = awaitLogs(1) { it.bodyValue?.asString() == "exported log" }.single()
                assertAppLogMatchesStamp(log, stampedStates)
                assertEquals("current", log.str(AppStateKeys.VALUE + "test"))
            },
        )
    }

    @Test
    fun `logs given to the app have one attribute per state and never the packed stamp with verbose rendering`() {
        assumeRecordedState(otelSdkMode)
        var stampedStates: Map<String, Pair<String, Boolean>> = emptyMap()
        testRule.runTest(
            instrumentedConfig = verboseConfig,
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("current", clock.now())
                    embrace.logInfo("exported log")
                }
            },
            assertAction = {
                val log = getDeliveredLogs(1) { it.body == "exported log" }.single()
                stampedStates = unpack(checkNotNull(log.attr(AppStateKeys.PACKED)))
            },
            otelExportAssertion = {
                val log = awaitLogs(1) { it.bodyValue?.asString() == "exported log" }.single()
                assertAppLogMatchesStamp(log, stampedStates)
                assertEquals("current", log.str(AppStateKeys.VALUE + "test"))
            },
        )
    }

    @Test
    fun `in the verbose rendering an app's span carries every value at its start and the values that changed at its end`() {
        assumeRecordedState(otelSdkMode)
        var stateNames: Set<String> = emptySet()
        var changeSeq = 0L
        testRule.runTest(
            instrumentedConfig = verboseConfig,
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("begin", clock.now())
                    val span = checkNotNull(embrace.startSpan("verbose-span"))
                    clock.tick(10)
                    source.onStateChange("finish", clock.now())
                    span.stop()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.changeLog()
                stateNames = changeLog.initialStateNames()
                changeSeq = changeLog.listedChanges().last { it.value == "finish" }.seq

                val payloadSpan = part.findSpanByName("verbose-span")
                assertEquals(emptyList<String>(), payloadSpan.attributes.keys().filter(::isValueKey))
                assertEquals(changeSeq.toString(), payloadSpan.attr(AppStateKeys.END_SEQ))
            },
            otelExportAssertion = {
                val span = awaitSpans(1) { it.name == "verbose-span" }.single()
                stateNames.forEach { name ->
                    assertNotNull("value of $name at the start", span.str(AppStateKeys.VALUE + name))
                }
                assertEquals("begin", span.str(AppStateKeys.VALUE + "test"))
                assertEquals("finish", span.str(AppStateKeys.END_VALUE + "test"))
                val endValueNames = span.keys()
                    .filter { it.startsWith(AppStateKeys.END_VALUE) }
                    .map { it.removePrefix(AppStateKeys.END_VALUE) }
                assertEquals(listOf("test"), endValueNames)
                assertEquals(changeSeq, span.num(AppStateKeys.END_SEQ))
                assertTrue(checkNotNull(span.num(AppStateKeys.SEQ)) < changeSeq)

                // the change event of the same moment carries the values after it
                val event = awaitLogs(1) {
                    it.eventName == AppStateKeys.CHANGE_EVENT && it.str(AppStateKeys.NEW_VALUE) == "finish"
                }.single()
                assertEquals("finish", event.str(AppStateKeys.VALUE + "test"))
                stateNames.forEach { assertNotNull(event.str(AppStateKeys.VALUE + it)) }
            },
        )
    }

    @Test
    fun `with association rendering an app's span has the two sequence numbers but no values`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("begin", clock.now())
                    val span = checkNotNull(embrace.startSpan("association-span"))
                    clock.tick(10)
                    source.onStateChange("finish", clock.now())
                    span.stop()
                }
            },
            otelExportAssertion = {
                val span = awaitSpans(1) { it.name == "association-span" }.single()
                assertEquals(emptyList<String>(), span.keys().filter(::isValueKey))
                assertTrue(checkNotNull(span.num(AppStateKeys.SEQ)) < checkNotNull(span.num(AppStateKeys.END_SEQ)))
            },
        )
    }

    @Test
    fun `an app's log exporter gets one change event for each listed change and a snapshot for each part that opens with values`() {
        assumeRecordedState(otelSdkMode)
        val limit = 100
        val refused = 3
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    repeat(limit + refused) { i -> source.onStateChange("value$i", clock.now()) }
                }
                clock.tick(100)
                source.onStateChange("between-parts", clock.now())
                clock.tick(100)
                recordSession {
                    source.onStateChange("second-part", clock.now())
                    embrace.logInfo("marker")
                }
            },
            assertAction = {
                val parts = getSessionEnvelopes(2)
                val first = parts[0].changeLog()
                val second = parts[1].changeLog()
                processId = checkNotNull(first.attr(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER))
                initialSeqs = listOf(first, second).map { checkNotNull(it.attr(AppStateKeys.INITIAL_SEQ)).toLong() }
                listedTests = first.listedChanges().filter { it.name == "test" } + second.listedChanges().filter { it.name == "test" }

                // none of it reaches Embrace's own logs
                val delivered = getDeliveredLogs(1)
                assertEquals(listOf("marker"), delivered.map { it.body })
                val stateEventKeys = setOf(AppStateKeys.NAME, AppStateKeys.NEW_VALUE, AppStateKeys.ENTITY_TYPE, AppStateKeys.ENTITY_ID)
                assertEquals(emptyList<String>(), delivered.single().attributes.keys().filter { it in stateEventKeys })
            },
            otelExportAssertion = {
                val expected = listedTests
                assertEquals(limit + 1, expected.size)
                val changes = awaitLogs(expected.size) {
                    it.eventName == AppStateKeys.CHANGE_EVENT && it.str(AppStateKeys.NAME) == "test"
                }
                assertEquals(expected.map { it.value }, changes.map { it.str(AppStateKeys.NEW_VALUE) })
                assertEquals(expected.map { it.seq }, changes.map { it.num(AppStateKeys.SEQ) })
                assertEquals(
                    listOf("UNKNOWN") + (0 until limit - 1).map { "value$it" } + listOf("between-parts"),
                    changes.map { it.str(AppStateKeys.PREVIOUS_VALUE) },
                )
                assertEquals(
                    "no event for a change a limit refused or one made with no part running",
                    emptyList<String>(),
                    changes.map { it.str(AppStateKeys.NEW_VALUE) }.filter { it == "between-parts" || it in refusedValues(limit, refused) },
                )

                val snapshots = awaitLogs(2) { it.isStateEvent(AppStateKeys.SNAPSHOT_EVENT) }
                assertEquals(initialSeqs, snapshots.map { it.num(AppStateKeys.SEQ) })
                assertEquals(listOf("UNKNOWN", "between-parts"), snapshots.map { it.str(AppStateKeys.VALUE + "test") })

                val stateEvents = changes + snapshots
                stateEvents.forEach { event ->
                    assertNotNull(event.eventName)
                    assertNotNull("every event carries a unique id", event.str("log.record.uid"))
                    assertNull(event.str(AppStateKeys.PACKED))
                    assertNull(event.str(EmbSessionAttributes.EMB_SESSION_PART_ID))
                    assertNull(event.str(EmbSessionAttributes.EMB_USER_SESSION_ID))
                    assertEquals(AppStateKeys.ENTITY_PROCESS, event.str(AppStateKeys.ENTITY_TYPE))
                    assertEquals(processId, event.str(AppStateKeys.ENTITY_ID))
                    val resourceKey = AttributeKey.stringKey(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER)
                    assertEquals(processId, event.resource.attributes.get(resourceKey))
                }
            },
        )
    }

    @Test
    fun `an app whose only exporter takes spans gets verbose values on its spans by default and no state events`() {
        assumeRecordedState(otelSdkMode)
        val spanExporter = FakeSpanExporter()
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            attachTestExporters = false,
            preSdkStartAction = { embrace.addSpanExporter(spanExporter) },
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("begin", clock.now())
                    val span = checkNotNull(embrace.startSpan("span-only-app"))
                    source.onStateChange("finish", clock.now())
                    span.stop()
                }
            },
            otelExportAssertion = {
                val span = spanExporter.exportedSpans.single { it.name == "span-only-app" }
                assertEquals("begin", span.attributes[AppStateKeys.VALUE + "test"])
                assertEquals("finish", span.attributes[AppStateKeys.END_VALUE + "test"])
                assertTrue(span.attributes[AppStateKeys.SEQ] is Long)
                assertTrue(span.attributes[AppStateKeys.END_SEQ] is Long)
                assertEquals(0, spanExporter.exportedSpans.count { it.name == AppStateKeys.CHANGE_LOG_SPAN })
                // an app with no log exporter or processor has no way to receive an event, so none rides on a span either
                assertEquals(
                    emptyList<String>(),
                    spanExporter.exportedSpans.flatMap { it.events }.map { it.name }.filter { it.startsWith(AppStateKeys.STEM) },
                )
            },
        )
    }

    @Test
    fun `the change log never reaches an app's exporter and no exported span carries more events than the limit`() {
        assumeRecordedState(otelSdkMode)
        val testChanges = 100
        val networkChanges = 40
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    repeat(testChanges) { i -> source.onStateChange("value$i", clock.now()) }
                    repeat(networkChanges) { i ->
                        simulateConnectivityChange(if (i % 2 == 0) ConnectivityStatus.Wifi(true) else ConnectivityStatus.Wan(true))
                    }
                    checkNotNull(embrace.startSpan("busy-span")).stop()
                }
            },
            assertAction = {
                // Embrace's own copy lists more events than a span may carry
                assertTrue(getSingleSessionEnvelope().changeLog().events.orEmpty().size > MAX_SPAN_EVENTS)
            },
            otelExportAssertion = {
                awaitSpans(1) { it.name == "busy-span" }
                assertEquals(0, awaitSpans(0) { it.name == AppStateKeys.CHANGE_LOG_SPAN }.size)
                assertEquals(0, awaitSpans(0) { it.events.size > MAX_SPAN_EVENTS || it.totalRecordedEvents > MAX_SPAN_EVENTS }.size)
            },
        )
    }

    @Test
    fun `app span processors see each state's value at a span's start and a changed one at its end, and what they write under the state prefix stays off Embrace's copy`() {
        assumeRecordedState(otelSdkMode)
        val observer = ObservingSpanProcessor()
        val writer = ObservingSpanProcessor(mapOf(AppStateKeys.VALUE + "test" to "copied"))
        testRule.runTest(
            instrumentedConfig = verboseConfig,
            persistedRemoteConfig = recordedStateConfig(),
            preSdkStartAction = {
                embrace.addSpanProcessor(observer)
                embrace.addSpanProcessor(writer)
            },
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("begin", clock.now())
                    val changing = checkNotNull(embrace.startSpan("changing-span"))
                    val steady = checkNotNull(embrace.startSpan("steady-span"))
                    clock.tick(10)
                    steady.stop()
                    source.onStateChange("finish", clock.now())
                    clock.tick(10)
                    changing.stop()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val payloadSpan = part.findSpanByName("changing-span")
                assertNull(payloadSpan.attr(AppStateKeys.VALUE + "test"))
                assertNull(payloadSpan.attr(AppStateKeys.END_VALUE + "test"))
                assertNotNull(payloadSpan.attr(AppStateKeys.SEQ))
                assertNotNull(payloadSpan.attr(AppStateKeys.END_SEQ))
            },
            otelExportAssertion = {
                assertEquals("begin", observer.atStart.getValue("changing-span")[AppStateKeys.VALUE + "test"])
                assertNull(observer.atStart.getValue("changing-span")[AppStateKeys.END_VALUE + "test"])
                assertEquals("finish", observer.atEnding.getValue("changing-span")[AppStateKeys.END_VALUE + "test"])
                assertEquals("finish", observer.atEnd.getValue("changing-span")[AppStateKeys.END_VALUE + "test"])

                // a span during which nothing changed has no end values
                assertEquals("begin", observer.atStart.getValue("steady-span")[AppStateKeys.VALUE + "test"])
                assertEquals(
                    emptyList<String>(),
                    observer.atEnd.getValue("steady-span").keys.filter { it.startsWith(AppStateKeys.END_VALUE) },
                )

                // the app's exporter is shown the SDK's value, not what a processor wrote
                val exported = awaitSpans(1) { it.name == "changing-span" }.single()
                assertEquals("begin", exported.str(AppStateKeys.VALUE + "test"))
            },
        )
    }

    @Test
    fun `an app's log processor gets change events on the replay thread and ordinary logs with a value for each state`() {
        assumeRecordedState(otelSdkMode)
        val seen = CopyOnWriteArrayList<ProcessedLog>()
        val processor = FakeLogRecordProcessor { log ->
            seen.add(ProcessedLog(log.eventName, log.body?.toString(), Thread.currentThread().name, log.attributes.toMap()))
        }
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            preSdkStartAction = { embrace.addLogRecordProcessor(processor) },
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("first", clock.now())
                    clock.tick(10)
                    source.onStateChange("second", clock.now())
                    embrace.logInfo("ordinary")
                }
            },
            otelExportAssertion = {
                // an event is exported after the processor has seen it
                awaitLogs(2) { it.eventName == AppStateKeys.CHANGE_EVENT && it.str(AppStateKeys.NAME) == "test" }

                val changes = seen.filter { it.eventName == AppStateKeys.CHANGE_EVENT && it.attributes[AppStateKeys.NAME] == "test" }
                assertEquals(listOf("first", "second"), changes.map { it.attributes[AppStateKeys.NEW_VALUE] })
                changes.forEach { assertTrue("thread ${it.thread}", it.thread.contains("state-replay")) }

                val ordinary = seen.single { it.body == "ordinary" }
                assertEquals("second", ordinary.attributes[AppStateKeys.VALUE + "test"])
                assertNotNull(ordinary.attributes[AppStateKeys.VALUE + "network"])
            },
        )
    }

    @Test
    fun `a log whose properties use the state prefix keeps the SDK's own stamp and has a foreign key blanked for the app`() {
        assumeRecordedState(otelSdkMode)
        var seq = 0L
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = { logWithStatePrefixProperties() },
            assertAction = {
                val log = getDeliveredLogs(1) { it.body == "spoofing log" }.single()
                val packed = checkNotNull(log.attr(AppStateKeys.PACKED))
                assertNotEquals("spoof", packed)
                assertEquals("current", unpack(packed)["test"]?.first)
                seq = checkNotNull(log.attr(AppStateKeys.SEQ)).toLong()
                assertNotEquals(999L, seq)
                assertNull(log.attr(AppStateKeys.VALUE + "test"))
            },
            otelExportAssertion = {
                val log = awaitLogs(1) { it.bodyValue?.asString() == "spoofing log" }.single()
                assertEquals("", log.str(AppStateKeys.STEM + "custom"))
                // keys that the stamp also sets end up with the stamp's values
                assertEquals("current", log.str(AppStateKeys.VALUE + "test"))
                assertEquals(seq, log.num(AppStateKeys.SEQ))
                assertNull(log.str(AppStateKeys.SEQ))
                assertEquals("the app's own packed key is blanked as well", "", log.str(AppStateKeys.PACKED))
            },
        )
    }

    @Test
    fun `a log whose properties use the state prefix has no foreign key at all in Embrace's copy`() {
        assumeRecordedState(otelSdkMode)
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = { logWithStatePrefixProperties() },
            assertAction = {
                val log = getDeliveredLogs(1) { it.body == "spoofing log" }.single()
                assertNull(log.attributes.toString(), log.attr(AppStateKeys.STEM + "custom"))
            },
        )
    }

    @Test
    fun `the process identifier an app sets on the resource gives way to the SDK's, which state events name as their entity`() {
        assumeRecordedState(otelSdkMode)
        var processId = ""
        testRule.runTest(
            persistedRemoteConfig = recordedStateConfig(),
            preSdkStartAction = { embrace.setResourceAttribute(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER, "the app's own") },
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("current", clock.now())
                    embrace.logInfo("resource log")
                }
            },
            assertAction = {
                processId = checkNotNull(getSingleSessionEnvelope().changeLog().attr(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER))
                assertNotEquals("the app's own", processId)
            },
            otelExportAssertion = {
                val resourceKey = AttributeKey.stringKey(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER)
                val log = awaitLogs(1) { it.bodyValue?.asString() == "resource log" }.single()
                assertEquals(processId, log.resource.attributes.get(resourceKey))
                val change = awaitLogs(1) { it.eventName == AppStateKeys.CHANGE_EVENT && it.str(AppStateKeys.NEW_VALUE) == "current" }
                    .single()
                assertEquals(processId, change.resource.attributes.get(resourceKey))
                assertEquals(processId, change.str(AppStateKeys.ENTITY_ID))
            },
        )
    }

    @Test
    fun `a span object retained from a processor's start callback reports end-of-span values after the span stops`() {
        assumeRecordedState(otelSdkMode)
        val keeper = KeepingSpanProcessor()
        testRule.runTest(
            instrumentedConfig = verboseConfig,
            persistedRemoteConfig = recordedStateConfig(),
            preSdkStartAction = { embrace.addSpanProcessor(keeper) },
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("begin", clock.now())
                    val span = checkNotNull(embrace.startSpan("kept-span"))
                    clock.tick(10)
                    source.onStateChange("finish", clock.now())
                    clock.tick(10)
                    span.stop()
                }
            },
            otelExportAssertion = {
                val exported = awaitSpans(1) { it.name == "kept-span" }.single()
                val kept = keeper.keptFromStart.getValue("kept-span").attributes
                assertEquals("begin", kept[AppStateKeys.VALUE + "test"])
                assertEquals("finish", kept[AppStateKeys.END_VALUE + "test"])
                assertEquals(exported.num(AppStateKeys.SEQ), kept[AppStateKeys.SEQ])
                assertEquals(exported.num(AppStateKeys.END_SEQ), kept[AppStateKeys.END_SEQ])
                assertEquals("finish", exported.str(AppStateKeys.END_VALUE + "test"))
            },
        )
    }

    @Test
    fun `in the association rendering a span processor cannot write under the state prefix through any setter`() {
        assertStemWritesRefused(FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(appStateRendering = "association")))
    }

    @Test
    fun `in the verbose rendering a span processor cannot write under the state prefix through any setter`() {
        assertStemWritesRefused(verboseConfig)
    }

    private fun assertStemWritesRefused(config: FakeInstrumentedConfig) {
        assumeRecordedState(otelSdkMode)
        val writer = KeepingSpanProcessor(writeUnderStem = true)
        val written = stemKeysWritten("start") + stemKeysWritten("ending")
        var startSeq = 0L
        var endSeq = 0L
        testRule.runTest(
            instrumentedConfig = config,
            persistedRemoteConfig = recordedStateConfig(),
            preSdkStartAction = { embrace.addSpanProcessor(writer) },
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("begin", clock.now())
                    val span = checkNotNull(embrace.startSpan("written-span"))
                    clock.tick(10)
                    source.onStateChange("finish", clock.now())
                    clock.tick(10)
                    span.stop()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changes = part.changeLog().listedChanges().filter { it.name == "test" }
                startSeq = changes.single { it.value == "begin" }.seq
                endSeq = changes.single { it.value == "finish" }.seq
                val span = part.findSpanByName("written-span")
                assertEquals(startSeq.toString(), span.attr(AppStateKeys.SEQ))
                assertEquals(endSeq.toString(), span.attr(AppStateKeys.END_SEQ))
                assertEquals(emptyList<String>(), span.attributes.keys().filter { it in written })
            },
            otelExportAssertion = {
                val exported = awaitSpans(1) { it.name == "written-span" }.single()
                assertEquals(startSeq, exported.num(AppStateKeys.SEQ))
                assertEquals(endSeq, exported.num(AppStateKeys.END_SEQ))
                assertEquals(emptyList<String>(), exported.keys().filter { it in written })
            },
        )
    }

    @Test
    fun `an app cannot set a state value on its own span, and neither Embrace's copy nor the app's exporter carries it`() {
        assumeRecordedState(otelSdkMode)
        var accepted = true
        testRule.runTest(
            instrumentedConfig = verboseConfig,
            persistedRemoteConfig = recordedStateConfig(),
            testCaseAction = {
                val source = findDataSource<TestStateDataSource>()
                recordSession {
                    source.onStateChange("current", clock.now())
                    val span = checkNotNull(embrace.startSpan("spoofed-span"))
                    accepted = span.addAttribute(AppStateKeys.VALUE + "test", "spoof")
                    span.stop()
                }
            },
            assertAction = {
                assertFalse("the call is refused", accepted)
                val span = getSingleSessionEnvelope().findSpanByName("spoofed-span")
                assertNotEquals("spoof", span.attr(AppStateKeys.VALUE + "test"))
                assertEquals(emptyList<String>(), span.attributes.keys().filter { it.startsWith(AppStateKeys.VALUE) })
            },
            otelExportAssertion = {
                val span = awaitSpans(1) { it.name == "spoofed-span" }.single()
                assertEquals("the SDK's own value", "current", span.str(AppStateKeys.VALUE + "test"))
            },
        )
    }

    private fun assertAppLogMatchesStamp(
        log: io.opentelemetry.kotlin.aliases.OtelJavaLogRecordData,
        stamped: Map<String, Pair<String, Boolean>>,
    ) {
        assertTrue(stamped.isNotEmpty())
        assertNull(log.str(AppStateKeys.PACKED))
        assertEquals(emptyList<String>(), log.keys().filter { it.startsWith(AppStateKeys.V1_STEM) })
        stamped.forEach { (name, value) ->
            assertEquals("value of $name", value.first, log.str(AppStateKeys.VALUE + name))
            assertEquals(
                "type of $name",
                if (value.second) AppStateKeys.SYSTEM else null,
                log.str(AppStateKeys.VALUE_TYPE + name),
            )
        }
        assertEquals(
            stamped.keys,
            log.keys().filter { it.startsWith(AppStateKeys.VALUE) && !it.startsWith(AppStateKeys.VALUE_TYPE) }
                .map { it.removePrefix(AppStateKeys.VALUE) }.toSet(),
        )
        assertNotNull(log.num(AppStateKeys.SEQ))
    }

    private fun isValueKey(key: String): Boolean =
        key.startsWith(AppStateKeys.VALUE) || key.startsWith(AppStateKeys.END_VALUE)

    private fun io.embrace.android.embracesdk.internal.payload.Span.initialStateNames(): Set<String> =
        attributes.keys()
            .filter { it.startsWith(AppStateKeys.INITIAL_VALUE) && !it.startsWith(AppStateKeys.INITIAL_VALUE_TYPE) }
            .map { it.removePrefix(AppStateKeys.INITIAL_VALUE) }
            .toSet()

    private fun refusedValues(limit: Int, refused: Int) = (limit until limit + refused).map { "value$it" }

    private fun EmbraceActionInterface.logWithStatePrefixProperties() {
        val source = findDataSource<TestStateDataSource>()
        recordSession {
            source.onStateChange("current", clock.now())
            embrace.logMessage(
                "spoofing log",
                Severity.INFO,
                mapOf(
                    AppStateKeys.PACKED to "spoof",
                    AppStateKeys.STEM + "custom" to "mine",
                    AppStateKeys.VALUE + "test" to "spoofed-value",
                    AppStateKeys.SEQ to "999",
                ),
            )
        }
    }

    private class ProcessedLog(val eventName: String?, val body: String?, val thread: String, val attributes: Map<String, Any>)

    private var processId: String = ""
    private var initialSeqs: List<Long> = emptyList()
    private var listedTests: List<ListedChange> = emptyList()

    internal companion object {
        private const val MAX_SPAN_EVENTS = 128

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
