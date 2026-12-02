package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.fakes.EmptyDefaultState
import io.embrace.android.embracesdk.fakes.EmptyDefaultStateDataSource
import io.embrace.android.embracesdk.fakes.LazyInitStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateValue
import io.embrace.android.embracesdk.fakes.UNPARSEABLE_HOSTED_TEXT
import io.embrace.android.embracesdk.fakes.UnboundedTestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.ReadStateJournal
import io.embrace.android.embracesdk.internal.state.StateChannels
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * What a session part that ends normally delivers when state is captured through the ordered recorder.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateRecorderFeatureTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = recorderTestRule()

    @Test
    fun `log stamps and span sequence numbers resolve against emb-states for every state`() {
        var spanOverChange = ""
        var spanWithNoChange = ""
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession {
                    setTestState("a")
                    embrace.logInfo("after-a")
                    val span = checkNotNull(embrace.startSpan("over-a-change"))
                    spanOverChange = checkNotNull(span.spanId)
                    setTestState("b")
                    embrace.logInfo("after-b")
                    span.stop()
                    val quiet = checkNotNull(embrace.startSpan("no-change"))
                    spanWithNoChange = checkNotNull(quiet.spanId)
                    clock.tick(5)
                    quiet.stop()
                }
                recordSession {
                    embrace.logInfo("next-part")
                }
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2)
                val logs = getSingleLogEnvelope()
                val changeLog = first.changeLog()
                assertEquals(1, first.findSpansByName("emb-states").size)
                assertEquals("state", changeLog.attr("emb.type"))
                assertEquals("true", changeLog.attr("emb.private"))

                // ids are a hash of the part id, checked against values computed independently below; no parent, no links
                val sessionSpan = first.findSessionPartSpan()
                val partId = checkNotNull(sessionSpan.attr("emb.session_part_id"))
                assertTrue(Regex("[0-9A-F]{32}").matches(partId))
                val digest = MessageDigest.getInstance("SHA-256").digest("states:$partId".toByteArray(Charsets.UTF_8))
                val hex = digest.joinToString("") { "%02x".format(it) }
                assertEquals(hex.substring(0, 32), changeLog.traceId)
                assertEquals(hex.substring(32, 48), changeLog.spanId)
                assertEquals("0000000000000000", changeLog.parentSpanId)
                assertNull(changeLog.links)
                assertEquals(Span.Status.UNSET, changeLog.status)
                assertEquals(sessionSpan.startTimeNanos, changeLog.startTimeNanos)
                assertEquals(sessionSpan.endTimeNanos, changeLog.endTimeNanos)
                assertSame(changeLog, first.data.spans?.last())
                listOf("emb.process_identifier", "emb.session_part_id", "emb.user_session_id").forEach { id ->
                    assertEquals(checkNotNull(sessionSpan.attr(id)), changeLog.attr(id))
                }

                // unpack each log's packed attribute and compare with emb-states replayed up to the log's sequence
                val afterA = logs.bodyLog("after-a")

                // the process state attribute that predates the recorder is still there, next to the stamp
                assertEquals("foreground", afterA.attr("emb.state"))
                val afterB = logs.bodyLog("after-b")
                assertEquals("a", afterA.stateValues()["test"])
                assertEquals("b", afterB.stateValues()["test"])
                assertEquals(afterA.stateSequence() + 1, afterB.stateSequence())
                listOf(afterA, afterB).forEach { log ->
                    assertEquals(changeLog.valuesAt(log.stateSequence()), log.stateValues())
                }
                assertEquals(ALL_STATES, afterA.stateValues().keys)
                assertNull(afterA.attr("emb.state.test"))

                // a span carries the number that held as it started, and the one at its end only if a state changed under it
                val over = first.findSpansByName("over-a-change").single { it.spanId == spanOverChange }
                assertEquals(afterA.stateSequence().toString(), over.attr("emb.app.state.seq"))
                assertEquals(afterB.stateSequence().toString(), over.attr("emb.app.state.end_seq"))
                assertEquals("a", changeLog.valuesAt(checkNotNull(over.attr("emb.app.state.seq")).toLong())["test"])
                assertEquals("b", changeLog.valuesAt(checkNotNull(over.attr("emb.app.state.end_seq")).toLong())["test"])
                val quiet = first.findSpansByName("no-change").single { it.spanId == spanWithNoChange }
                assertEquals(afterB.stateSequence().toString(), quiet.attr("emb.app.state.seq"))
                assertNull(quiet.attr("emb.app.state.end_seq"))
                val valueKeys = first.data.spans.orEmpty().flatMap { it.attributes.orEmpty() }.mapNotNull { it.key }
                    .filter { it.startsWith("emb.app.state.value") || it.startsWith("emb.app.state.end_value") }
                assertTrue(valueKeys.isEmpty())

                // no span is kept for each state, and the next part starts from where this one ended
                assertTrue(first.findSpansOfType(EmbType.State).all { it.name == "emb-states" })
                val nextLog = second.changeLog()
                assertEquals("b", nextLog.attr("emb.app.state.initial_value.test"))
                assertEquals(nextLog.valuesAt(Long.MAX_VALUE).keys, afterA.stateValues().keys)
                val next = logs.bodyLog("next-part")
                assertEquals(nextLog.valuesAt(next.stateSequence()), next.stateValues())
            },
        )
    }

    @Test
    fun `generated values carry the system marker in packed text, initial values and change events`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(bgActivityCapture = true)),
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                embrace.logInfo("before-any-screen")
                findDataSource<TestStateDataSource>().onStateChange(MADE_UP_VALUE, clock.now())
                embrace.logInfo("made-up-test-value")
                recordSession()
                embrace.logInfo("in-background")
            },
            assertAction = {
                val logs = getSingleLogEnvelope()
                val beforeText = checkNotNull(logs.bodyLog("before-any-screen").attr("emb.app.state.packed"))
                val before = unpack(beforeText)
                assertEquals("Initializing" to true, before["screen-automatic"])
                assertEquals(false, before.getValue("network").second)
                assertEquals("UNKNOWN" to false, before["test"])
                assertTrue(beforeText.contains("screen-automatic~Initializing"))
                val madeUp = unpack(checkNotNull(logs.bodyLog("made-up-test-value").attr("emb.app.state.packed")))
                assertEquals(MADE_UP_VALUE.toString() to true, madeUp["test"])
                val background = unpack(checkNotNull(logs.bodyLog("in-background").attr("emb.app.state.packed")))
                assertEquals("Backgrounded" to true, background["screen-automatic"])

                // the background part that starts with the SDK has initial_seq 0 and no initial values; every state's
                // first value shows up as an event
                val firstPart = getSessionEnvelopes(1, state = ProcessState.BACKGROUND).single()
                val opening = firstPart.changeLog()
                assertEquals("0", opening.attr("emb.app.state.initial_seq"))
                assertTrue(opening.attributes.orEmpty().none { checkNotNull(it.key).startsWith("emb.app.state.initial_value") })
                assertEquals(1L, opening.eventSequences().first())
                assertNull(firstPart.findSessionPartSpan().attr("emb.app.state.seq"))
                val initializing = opening.eventsOf("screen-automatic").first()
                assertEquals("Initializing", initializing["emb.app.state.new_value"])
                assertEquals("system", initializing["emb.app.state.new_value_type"])
                assertNull(opening.eventsOf("network").first()["emb.app.state.new_value_type"])
                val madeUpEvent = opening.eventsOf("test").single { it["emb.app.state.new_value"] == MADE_UP_VALUE.toString() }
                assertEquals("system", madeUpEvent["emb.app.state.new_value_type"])
            },
        )
    }

    @Test
    fun `change events use the reporter's timestamp, and out-of-range timestamps are rejected and counted`() {
        var lateTimeMs = 0L
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession {
                    clock.tick(1_000)
                    lateTimeMs = clock.now() - 600
                    val source = findDataSource<TestStateDataSource>()
                    source.onStateChange("early", clock.now())
                    source.onStateChange("reported-late", lateTimeMs)
                    source.onStateChange("from-the-future", clock.now() + 1)
                    source.onStateChange("from-before-the-process", 0L)
                    embrace.logInfo("after")
                    // refused with its time, the same value is a change once it is reported with a time in range
                    source.onStateChange("from-the-future", clock.now())
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val events = envelope.changeLog().events.orEmpty().filter { it.name == "emb-state-test" }
                assertEquals(
                    listOf("early", "reported-late", "from-the-future"),
                    events.map { event -> event.attributes?.single { it.key == "emb.app.state.new_value" }?.data },
                )
                assertEquals(lateTimeMs * 1_000_000, events[1].timestampNanos)
                assertTrue(checkNotNull(events[0].timestampNanos) > checkNotNull(events[1].timestampNanos))
                val sequences = envelope.changeLog().eventsOf("test").map { checkNotNull(it["emb.app.state.seq"]).toLong() }
                assertEquals(sequences.sorted(), sequences)
                assertEquals("reported-late", getSingleLogEnvelope().bodyLog("after").stateValues()["test"])
                assertEquals("2", envelope.limitCount("state_change_time"))
            },
        )
    }

    @Test
    fun `over its change limit a state still updates log stamps, and emb-states reports the unlisted count and final value`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession {
                    repeat(105) { setTestState("v$it") }
                    embrace.logInfo("past-the-limit")
                    findDataSource<LazyInitStateDataSource>().onStateChange("moved", clock.now(), droppedTransitions = 3)
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.changeLog()
                assertEquals((0 until 100).map { "v$it" }, changeLog.eventsOf("test").map { it["emb.app.state.new_value"] })
                assertEquals("100", changeLog.attr("emb.app.state.change_limit.test"))
                assertEquals("5", changeLog.attr("emb.app.state.dropped_count.test"))
                assertEquals("5", changeLog.attr("emb.app.state.dropped_changes"))
                assertEquals("v104", changeLog.attr("emb.app.state.final_value.test"))
                assertNull(changeLog.attr("emb.app.state.truncated"))
                assertNull(changeLog.attr("emb.app.state.global_change_limit"))

                // the stamp follows the true sequence past the limit, and the last change of the state is where the part says
                val log = getSingleLogEnvelope().bodyLog("past-the-limit")
                assertEquals("v104", log.stateValues()["test"])
                assertEquals(log.stateSequence().toString(), changeLog.attr("emb.app.state.final_seq.test"))
                assertFalse(log.stateSequence() in changeLog.eventSequences())
                assertEquals(changeLog.valuesAt(log.stateSequence()) - "test", log.stateValues() - "test")

                // drops the instrumentation reported are counted for their state, which keeps no final value for them
                assertEquals("3", changeLog.attr("emb.app.state.dropped_count.lazy-init"))
                assertNull(changeLog.attr("emb.app.state.final_value.lazy-init"))
                assertNull(changeLog.attr("emb.app.state.change_limit.lazy-init"))
                assertEquals("5", envelope.limitCount("state_change_limit"))
            },
        )
    }

    @Test
    fun `the global change limit of 10000 trips only for a state declared with a higher limit`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession {
                    val source = findDataSource<UnboundedTestStateDataSource>()
                    repeat(10_010) { source.onStateChange("v$it", clock.now()) }
                    embrace.logInfo("past-the-limit")
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.changeLog()
                assertEquals(10_000, changeLog.events.orEmpty().size)
                assertEquals("10000", changeLog.attr("emb.app.state.global_change_limit"))
                assertNull(changeLog.attr("emb.app.state.change_limit.test-unbounded"))
                val dropped = checkNotNull(changeLog.attr("emb.app.state.dropped_changes")).toInt()
                assertTrue(dropped >= 10)
                assertEquals("v10009", changeLog.attr("emb.app.state.final_value.test-unbounded"))
                assertEquals("v10009", getSingleLogEnvelope().bodyLog("past-the-limit").stateValues()["test-unbounded"])
                assertEquals(dropped.toString(), envelope.limitCount("state_global_change_limit"))
            },
        )
    }

    @Test
    fun `updates made with no part open appear as a per-state count and as the next part's initial values`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession { setTestState("in-first-part") }
                setTestState("between-1")
                setTestState("between-2")
                embrace.logInfo("between-parts")
                recordSession { embrace.logInfo("second-part") }
                setTestState("after-the-last-part")
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2)
                val firstLog = first.changeLog()
                val secondLog = second.changeLog()
                val listed = (firstLog.eventsOf("test") + secondLog.eventsOf("test")).map { it["emb.app.state.new_value"] }
                assertEquals(listOf("in-first-part"), listed)
                assertEquals("2", secondLog.attr("emb.app.state.not_in_session_count.test"))
                assertEquals("between-2", secondLog.attr("emb.app.state.initial_value.test"))

                // the log emitted with no part open: latest value, and first.close < its sequence <= second.initial_seq
                val between = getSingleLogEnvelope().bodyLog("between-parts")
                assertEquals("between-2", between.stateValues()["test"])
                val initialSequence = checkNotNull(secondLog.attr("emb.app.state.initial_seq")).toLong()
                assertTrue(between.stateSequence() <= initialSequence)
                assertTrue(between.stateSequence() > firstLog.closingSequence())

                // initial_seq of the second span == closing sequence of the first + the second's not_in_session counts
                assertEquals(firstLog.closingSequence(), initialSequence - secondLog.notInSessionTotal())
                val counts = secondLog.attributes.orEmpty().filter { checkNotNull(it.key).contains("not_in_session_count") }
                assertTrue(counts.none { it.data == "0" })

                // the value set once the second part had ended is in neither span
                val everything = listOf(firstLog, secondLog).flatMap { log ->
                    log.attributes.orEmpty() + log.events.orEmpty().flatMap { it.attributes.orEmpty() }
                }
                assertTrue(everything.none { it.data == "after-the-last-part" })
            },
        )
    }

    @Test
    fun `undeclared attribute keys are stripped from change events`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange(
                        newState = "with-attributes",
                        transitionTimeMs = clock.now(),
                        transitionAttributes = mapOf(
                            "test.kept" to "1",
                            "emb.app.state.seq" to "999",
                            "emb.app.state.new_value" to "forged",
                            "emb.state.x" to "2",
                            "undeclared" to "3",
                        ),
                    )
                }
            },
            assertAction = {
                val event = getSingleSessionEnvelope().changeLog().eventsOf("test").single()
                assertEquals(setOf("emb.app.state.seq", "emb.app.state.new_value", "test.kept"), event.keys)
                assertEquals("with-attributes", event["emb.app.state.new_value"])
                assertEquals("1", event["test.kept"])
                assertNotEquals("999", event["emb.app.state.seq"])
            },
        )
    }

    @Test
    fun `a 2801 character value is truncated to 2000 in the stamp and in emb-states`() {
        val long = "screen-".repeat(400)
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession {
                    setTestState(long + "a")
                    setTestState(long + "b")
                    embrace.logInfo("after")
                }
            },
            assertAction = {
                // the two differ only past the cut, so they are one value and one change
                val event = getSingleSessionEnvelope().changeLog().eventsOf("test").single()
                val listed = checkNotNull(event["emb.app.state.new_value"])
                assertEquals(2_000, listed.length)
                assertTrue(listed.endsWith("..."))
                assertEquals(long.take(1_997), listed.dropLast(3))
                assertEquals(listed, checkNotNull(getSingleLogEnvelope().data.logs).single().stateValues()["test"])
            },
        )
    }

    @Test
    fun `a part transition does no journal IO on the calling thread and creates no per-state span`() {
        var dirsWhileHeld = -1
        var dirsOnceWritten = -1
        var opening: Map<String, String>? = null
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession { setTestState("a") }
                val writer = testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker)
                val dirsBefore = partDirsOnDisk().size
                writer.blockingMode = true
                recordSession {
                    // the part has changed on this thread, and its folder and journal are still the worker's to make
                    dirsWhileHeld = partDirsOnDisk().size - dirsBefore
                    writer.blockingMode = false
                    dirsOnceWritten = partDirsOnDisk().size - dirsBefore
                    val journal = journalOnDisk(partDirsOnDisk().last()) as ReadStateJournal.Contents
                    opening = journal.lastListedValues().let { values ->
                        (0 until values.size).associate { values.nameAt(it) to values.valueAt(it).text }
                    }
                }
            },
            assertAction = {
                assertEquals(0, dirsWhileHeld)
                assertEquals(1, dirsOnceWritten)

                // what the part opened with holds each state's value once
                val second = getSessionEnvelopes(2).last()
                assertEquals(ALL_STATES, checkNotNull(opening).keys)
                assertEquals("a", checkNotNull(opening)["test"])
                assertEquals("a", second.changeLog().attr("emb.app.state.initial_value.test"))
                assertTrue(second.findSpansOfType(EmbType.State).all { it.name == "emb-states" })
            },
        )
    }

    @Test
    fun `an event bus subscriber observes each declaration and update`() {
        val seen = CopyOnWriteArrayList<StateUpdate>()
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                eventBus.addHandler(StateChannels.UPDATE) { seen.add(it) }
                recordSession {
                    setTestState("one")
                    setTestState("one")
                    setTestState("two")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                assertEquals(listOf("one", "two"), seen.filter { it.declaration.name == "test" }.map { it.value.text })

                // nothing reaches the change log except by an update on the bus
                val listed = changeLog.events.orEmpty().map { event ->
                    val value = event.attributes?.single { it.key == "emb.app.state.new_value" }?.data
                    checkNotNull(event.name).removePrefix("emb-state-") to value
                }
                val published = seen.map { it.declaration.name to it.value.text }
                assertTrue(published.containsAll(listed))
            },
        )
    }

    @Test
    fun `reportState updates a state that accepts hosted values, last call winning`() {
        var hostedTimeMs = 0L
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession {
                    val hosted = EmbraceInternalApi.internalInterface
                    clock.tick(100)
                    hostedTimeMs = clock.now() - 40
                    hosted.reportState("test", "HostedScreen", hostedTimeMs)
                    embrace.logInfo("after-hosted")
                    hosted.reportState("network", "wifi", clock.now())
                    hosted.reportState("made-up-state", "x", clock.now())
                    hosted.reportState("test", UNPARSEABLE_HOSTED_TEXT, clock.now())
                    hosted.reportState("test", "TooEarly", 1L)

                    // "native" was the data source's value before the hosted call; setting it again must produce an update
                    setTestState("native")
                    hosted.reportState("test", "HostedAgain", clock.now())
                    setTestState("native")
                    hosted.reportState("screen-automatic", "RouteFromHosted", clock.now())
                    embrace.logInfo("after-all")
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val events = envelope.changeLog().events.orEmpty().filter { it.name == "emb-state-test" }
                val values = events.map { event -> event.attributes?.single { it.key == "emb.app.state.new_value" }?.data }
                assertEquals(listOf("HostedScreen", "native", "HostedAgain", "native"), values)
                assertEquals(hostedTimeMs * 1_000_000, events.first().timestampNanos)
                val logs = getSingleLogEnvelope()
                assertEquals("HostedScreen", logs.bodyLog("after-hosted").stateValues()["test"])
                assertEquals("native", logs.bodyLog("after-all").stateValues()["test"])
                assertEquals("RouteFromHosted", logs.bodyLog("after-all").stateValues()["screen-automatic"])
                assertFalse(envelope.changeLog().eventsOf("network").any { it["emb.app.state.new_value"] == "wifi" })

                // each kind of refused report is counted, and every call counts as a use of the hosted interface
                assertEquals("2", envelope.limitCount("state_undeclared_update"))
                assertEquals("1", envelope.limitCount("state_hosted_value"))
                assertEquals("1", envelope.limitCount("state_change_time"))
                assertEquals("7", envelope.findSessionPartSpan().attr("emb.usage.report_state"))
            },
        )
    }

    @Test
    fun `an empty string reported through reportState or a data source adds no change and moves no log stamp`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession {
                    val hosted = EmbraceInternalApi.internalInterface
                    clock.tick(100)
                    hosted.reportState("test", "Cart", clock.now())
                    hosted.reportState("screen-automatic", "Route", clock.now())
                    embrace.logInfo("before")

                    hosted.reportState("test", "", clock.now())
                    hosted.reportState("screen-automatic", "", clock.now())
                    setTestState("")

                    // an out-of-range timestamp on top of it does not change which count is made
                    hosted.reportState("test", "", 1L)

                    // where the report would not be taken anyway, having no text does not change how it is counted
                    hosted.reportState("network", "", clock.now())
                    hosted.reportState("made-up-state", "", clock.now())
                    embrace.logInfo("after")
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.changeLog()
                assertEquals(listOf("Cart"), changeLog.eventsOf("test").map { it["emb.app.state.new_value"] })
                assertTrue(changeLog.eventsOf("screen-automatic").any { it["emb.app.state.new_value"] == "Route" })
                assertTrue(changeLog.events.orEmpty().none { event -> event.attributes.orEmpty().any { it.data == "" } })

                // the next log is stamped as the one before the reports was
                val logs = getSingleLogEnvelope()
                val before = logs.bodyLog("before")
                val after = logs.bodyLog("after")
                assertEquals("Cart", after.stateValues()["test"])
                assertEquals("Route", after.stateValues()["screen-automatic"])
                assertEquals(before.stateValues(), after.stateValues())
                assertEquals(before.stateSequence(), after.stateSequence())

                assertEquals("4", envelope.limitCount("state_hosted_value"))
                assertEquals("2", envelope.limitCount("state_undeclared_update"))
                assertNull(envelope.limitCount("state_change_time"))
            },
        )
    }

    @Test
    fun `EmptyDefaultStateDataSource adds nothing to logs or emb-states before its first non-empty onStateChange`() {
        var firstValueMs = 0L
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession {
                    val hosted = EmbraceInternalApi.internalInterface
                    val source = addDataSource(::EmptyDefaultStateDataSource)
                    clock.tick(10)

                    // the recorder has not heard of the state, so it cannot route a hosted report to the data source
                    hosted.reportState(EmptyDefaultState.NAME, "hosted-too-soon", clock.now())
                    source.onStateChange("", clock.now(), droppedTransitions = 2)
                    embrace.logInfo("before")

                    clock.tick(10)
                    firstValueMs = clock.now() - 5
                    source.onStateChange("first", firstValueMs)
                    hosted.reportState(EmptyDefaultState.NAME, "hosted", clock.now())
                    embrace.logInfo("after")
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.changeLog()
                val listed = changeLog.events.orEmpty().filter { it.name == "emb-state-${EmptyDefaultState.NAME}" }
                val values = listed.map { event -> event.attributes?.single { it.key == "emb.app.state.new_value" }?.data }
                assertEquals(listOf("first", "hosted"), values)
                assertEquals(firstValueMs * 1_000_000, listed.first().timestampNanos)
                assertEquals("2", changeLog.attr("emb.app.state.dropped_count.${EmptyDefaultState.NAME}"))

                val logs = getSingleLogEnvelope()
                assertFalse(EmptyDefaultState.NAME in logs.bodyLog("before").stateValues())
                assertEquals("hosted", logs.bodyLog("after").stateValues()[EmptyDefaultState.NAME])

                // the default and the empty report are each counted, and so is the hosted report that had nowhere to go
                assertEquals("2", envelope.limitCount("state_hosted_value"))
                assertEquals("1", envelope.limitCount("state_undeclared_update"))
            },
        )
    }

    @Test
    fun `concurrent reporters get unique consecutive sequence numbers and every log stamp matches a replay of emb-states`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession {
                    val now = clock.now()
                    val test = findDataSource<TestStateDataSource>()
                    val lazy = findDataSource<LazyInitStateDataSource>()
                    val unbounded = findDataSource<UnboundedTestStateDataSource>()
                    val reporters = listOf<(String) -> Unit>(
                        { test.onStateChange(it, now) },
                        { lazy.onStateChange(it, now) },
                        { unbounded.onStateChange(it, now) },
                    )
                    val barrier = CyclicBarrier(reporters.size + 1)
                    val done = CountDownLatch(reporters.size + 1)
                    reporters.forEachIndexed { index, report ->
                        thread {
                            barrier.await()
                            repeat(CONCURRENT_CHANGES) {
                                report("t$index-$it")
                                Thread.yield()
                            }
                            done.countDown()
                        }
                    }
                    thread {
                        barrier.await()
                        repeat(CONCURRENT_LOGS) {
                            embrace.logInfo("concurrent-$it")
                            Thread.yield()
                        }
                        done.countDown()
                    }
                    assertTrue(done.await(60, TimeUnit.SECONDS))
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val sequences = changeLog.eventSequences()
                assertEquals(sequences.sorted(), sequences)
                assertEquals(sequences.size, sequences.toSet().size)
                listOf("test", "lazy-init", "test-unbounded").forEachIndexed { index, state ->
                    assertEquals(
                        (0 until CONCURRENT_CHANGES).map { "t$index-$it" },
                        changeLog.eventsOf(state).map { it["emb.app.state.new_value"] },
                    )
                }

                // for every log: unpacked values == emb-states replayed up to the log's sequence
                val logs = checkNotNull(getSingleLogEnvelope().data.logs)
                assertEquals(CONCURRENT_LOGS, logs.size)
                logs.forEach { log -> assertEquals(changeLog.valuesAt(log.stateSequence()), log.stateValues()) }
            },
        )
    }

    @Test
    fun `a log and a span made between two changes one millisecond apart carry the first change's sequence`() {
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession {
                    clock.tick(1)
                    findDataSource<TestStateDataSource>().onStateChange("first", clock.now())
                    embrace.logInfo("between")
                    checkNotNull(embrace.startSpan("between")).stop()
                    clock.tick(1)
                    findDataSource<LazyInitStateDataSource>().onStateChange("second", clock.now())
                }
            },
            assertAction = {
                val envelope = getSingleSessionEnvelope()
                val changeLog = envelope.changeLog()
                val first = checkNotNull(changeLog.eventsOf("test").single()["emb.app.state.seq"]).toLong()
                val second = checkNotNull(changeLog.eventsOf("lazy-init").single()["emb.app.state.seq"]).toLong()
                assertEquals(first + 1, second)
                assertEquals(first, getSingleLogEnvelope().bodyLog("between").stateSequence())
                assertEquals(first.toString(), envelope.findSpansByName("between").single().attr("emb.app.state.seq"))
            },
        )
    }

    @Test
    fun `spans given explicit times are numbered by those times, or not at all once the times are too old to place`() {
        var afterA = 0L
        var afterB = 0L
        testRule.runTest(
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession {
                    setTestState("a")
                    clock.tick(10)
                    afterA = clock.now()
                    val stoppedLater = checkNotNull(embrace.startSpan("stopped-with-an-old-end-time"))
                    clock.tick(10)
                    setTestState("b")
                    clock.tick(10)
                    afterB = clock.now()
                    clock.tick(10)
                    setTestState("c")
                    clock.tick(10)
                    assertTrue(embrace.recordCompletedSpan("placed", afterA, afterB))

                    // enough later changes that neither time is in the recorder's recent history any more
                    repeat(CHANGES_TO_AGE_OUT) { setTestState("later-$it") }
                    assertTrue(embrace.recordCompletedSpan("too-old", afterA, afterB))
                    assertTrue(stoppedLater.stop(endTimeMs = afterB))
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val listed = part.changeLog().eventsOf("test")
                val sequenceOf = { value: String -> listed.single { it["emb.app.state.new_value"] == value }["emb.app.state.seq"] }

                val placed = part.findSpansByName("placed").single()
                assertEquals(sequenceOf("a"), placed.attr("emb.app.state.seq"))
                assertEquals(sequenceOf("b"), placed.attr("emb.app.state.end_seq"))

                val tooOld = part.findSpansByName("too-old").single()
                assertNull(tooOld.attr("emb.app.state.seq"))
                assertNull(tooOld.attr("emb.app.state.end_seq"))

                // started live, so it has a start number, and its end time can no longer be matched to one
                val stoppedLater = part.findSpansByName("stopped-with-an-old-end-time").single()
                assertEquals(sequenceOf("a"), stoppedLater.attr("emb.app.state.seq"))
                assertNull(stoppedLater.attr("emb.app.state.end_seq"))
            },
        )
    }

    @Test
    fun `with background parts captured each part opens at the sequence the one before closed at, with no tally between`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(bgActivityCapture = true)),
            persistedRemoteConfig = RECORDER_ON,
            testCaseAction = {
                recordSession { setTestState("in-first-foreground") }
                setTestState("in-background")
                recordSession { setTestState("in-second-foreground") }
            },
            assertAction = {
                val foreground = getSessionEnvelopes(2)
                val background = getSessionEnvelopes(2, ProcessState.BACKGROUND)
                val changeLogs = (foreground + background).map { it.changeLog() }.sortedBy { it.startTimeNanos }

                // each value is listed in exactly one part
                val listed = changeLogs.flatMap { log -> log.eventsOf("test").map { it["emb.app.state.new_value"] } }
                assertEquals(1, listed.count { it == "in-first-foreground" })
                assertEquals(1, listed.count { it == "in-background" })
                assertEquals(1, listed.count { it == "in-second-foreground" })

                // and the parts chain without a gap: no part after the first has anything that happened outside a part
                changeLogs.zipWithNext().forEach { (earlier, later) ->
                    assertEquals(earlier.closingSequence(), checkNotNull(later.attr("emb.app.state.initial_seq")).toLong())
                    assertEquals(0L, later.notInSessionTotal())
                }
            },
        )
    }

    private fun EmbraceActionInterface.setTestState(value: String) {
        clock.tick(1)
        findDataSource<TestStateDataSource>().onStateChange(value, clock.now())
    }

    private fun Envelope<LogPayload>.bodyLog(body: String): Log = checkNotNull(data.logs).single { it.body == body }

    private companion object {
        const val CONCURRENT_CHANGES = 90
        const val CONCURRENT_LOGS = 40
        const val CHANGES_TO_AGE_OUT = 70
        val MADE_UP_VALUE = TestStateValue.SystemValue("sys")
        val ALL_STATES = setOf("test", "lazy-init", "test-unbounded", "screen-automatic", "network", "power")
    }
}
