package io.embrace.android.embracesdk.testcases.state

import java.security.MessageDigest
import io.embrace.android.embracesdk.internal.payload.EnvelopeResource
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import io.embrace.android.embracesdk.Severity
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.KeyedStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import java.io.File

/**
 * What a session part's payload and its logs hold of app state with the newer state model on, observed through the whole SDK.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateV2PayloadTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR, ::stateV2Setup)

    @Test
    fun `a change is on the next log and the next span and opens the next part`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    reportTestState("first")
                    embrace.logMessage("after first", Severity.INFO)
                    embrace.startSpan("after first")?.stop()
                    clock.tick(1)
                    reportTestState("second")
                }
                recordSession {
                    embrace.logMessage("next part", Severity.INFO)
                }
            },
            assertAction = {
                val (firstPart, secondPart) = getSessionEnvelopes(2)
                val changeLog = firstPart.changeLog()
                val firstChange = changeLog.changeTo("test", "first")
                val logs = getSingleLogEnvelope().getLogs { true }

                val log = logs.single { it.body == "after first" }
                assertEquals("first", unpackStates(checkNotNull(log.attr(PACKED)))["test"])
                assertEquals(firstChange.sequence().toString(), log.attr(SEQ))
                assertEquals(firstChange.sequence().toString(), firstPart.span("after first").attr(SEQ))
                assertEquals("second", secondPart.changeLog().attr("emb.app.state.initial_value.test"))
                assertEquals("second", unpackStates(checkNotNull(logs.single { it.body == "next part" }.attr(PACKED)))["test"])
            },
        )
    }

    @Test
    fun `two changes one millisecond apart get distinct sequence numbers and telemetry in between uses the earlier one`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val across = embrace.startSpan("across")
                    reportTestState("a")
                    embrace.logMessage("between", Severity.INFO)
                    val between = embrace.startSpan("between")
                    clock.tick(1)
                    reportKeyedState("b")
                    embrace.startSpan("quiet")?.stop()
                    between?.stop()
                    across?.stop()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.changeLog()
                val first = changeLog.changeTo("test", "a")
                val second = changeLog.changeTo(KeyedStateDataSource.STATE_NAME, "b")
                assertEquals(first.sequence() + 1, second.sequence())
                assertEquals(1L, (checkNotNull(second.timestampNanos) - checkNotNull(first.timestampNanos)).nanosToMillis())

                // events are sorted by sequence number
                val numbers = checkNotNull(changeLog.events).map { it.sequence() }
                assertEquals(numbers.sorted(), numbers)
                assertEquals(numbers.distinct(), numbers)

                val log = getSingleLogEnvelope().getLogs { it.body == "between" }.single()
                assertEquals(first.sequence().toString(), log.attr(SEQ))

                // spans get the start sequence number, plus an end one only when something changed in between
                val between = part.span("between")
                assertEquals(first.sequence().toString(), between.attr(SEQ))
                assertEquals(second.sequence().toString(), between.attr(END_SEQ))
                val across = part.span("across")
                assertEquals((first.sequence() - 1).toString(), across.attr(SEQ))
                assertEquals(second.sequence().toString(), across.attr(END_SEQ))
                val quiet = part.span("quiet")
                assertEquals(second.sequence().toString(), quiet.attr(SEQ))
                assertNull(quiet.attr(END_SEQ))

                // start and end can be resolved using only the change list inside this payload
                assertEquals("UNKNOWN", changeLog.valuesAt(checkNotNull(across.attr(SEQ)).toLong())["test"])
                assertEquals("a", changeLog.valuesAt(checkNotNull(across.attr(END_SEQ)).toLong())["test"])
                assertEquals("b", changeLog.valuesAt(second.sequence())[KeyedStateDataSource.STATE_NAME])
                // apart from the change log itself, a span carries the two numbers and never a value
                val others = part.data.spans.orEmpty().filter { it.name != "emb-states" }
                assertTrue(others.all { span -> span.stateAttributes().keys.all { it == SEQ || it == END_SEQ } })
            },
        )
    }

    @Test
    fun `replaying the listed changes up to a log's sequence number reproduces that log's packed values`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    repeat(20) { i ->
                        reportTestState("t$i")
                        embrace.logMessage("log-a-$i", Severity.INFO)
                        reportKeyedState("k$i")
                        embrace.logMessage("log-b-$i", Severity.WARNING)
                    }
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val logs = getSingleLogEnvelope().getLogs { it.body?.startsWith("log-") == true }
                assertEquals(40, logs.size)
                logs.forEach { log ->
                    val stamped = unpackStates(checkNotNull(log.attr(PACKED))).mapValues { it.value.removePrefix("~") }
                    assertEquals(log.body, changeLog.valuesAt(checkNotNull(log.attr(SEQ)).toLong()), stamped)
                    // a single packed attribute regardless of the state count
                    assertEquals(listOf(PACKED, SEQ), log.attributes.orEmpty().mapNotNull { it.key }.filter { it.startsWith(STEM) })
                }
            },
        )
    }

    @Test
    fun `when background activity is recorded, the opening part of a launch starts from zero and lists each first value as a change`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(bgActivityCapture = true)),
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                embrace.logMessage("early", Severity.INFO)
                recordSession { }
            },
            assertAction = {
                val first = getSessionEnvelopes(1, ProcessState.BACKGROUND).single()
                val changeLog = first.changeLog()
                assertEquals("0", changeLog.attr(INITIAL_SEQ))
                assertTrue(changeLog.stateAttributes().keys.none { it.startsWith("emb.app.state.initial_value") })
                assertTrue(changeLog.stateAttributes().keys.none { it.startsWith("emb.app.state.not_in_session_count") })
                assertNull(checkNotNull(first.getSessionPartSpan()).attr(SEQ))

                // data sources publish an initial value immediately, either "unknown" or their own placeholder
                val events = checkNotNull(changeLog.events)
                assertEquals((1L..events.size).toList(), events.map { it.sequence() })
                val firstValues = events.groupBy { it.stateName() }.mapValues { it.value.first() }
                assertEquals("unknown", firstValues.getValue("network").attr(NEW_VALUE))
                assertEquals("unknown", firstValues.getValue("power").attr(NEW_VALUE))
                assertEquals("Initializing", firstValues.getValue("screen-automatic").attr(NEW_VALUE))
                assertEquals("UNKNOWN", firstValues.getValue("test").attr(NEW_VALUE))

                // a placeholder an app could also have given is marked, and a value an app never gives is not
                assertEquals("system", firstValues.getValue("screen-automatic").attr("emb.app.state.new_value_type"))
                assertNull(firstValues.getValue("network").attr("emb.app.state.new_value_type"))
                assertNull(firstValues.getValue("power").attr("emb.app.state.new_value_type"))

                // power saving goes on to say which mode it is in, whichever that is
                val powerValues = events.filter { it.stateName() == "power" }.map { it.attr(NEW_VALUE) }
                assertEquals(listOf("unknown", "normal"), powerValues)

                // from then on every log carries a value for every one of them
                val early = getSingleLogEnvelope().getLogs { it.body == "early" }.single()
                val stamped = unpackStates(checkNotNull(early.attr(PACKED)))
                assertEquals(firstValues.keys, stamped.keys)
                assertEquals("~Initializing", stamped["screen-automatic"])
            },
        )
    }

    @Test
    fun `generated values are flagged in the packed form, in events and for exporters`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    reportTestState(MadeUpValue("made-up"))
                    reportKeyedState("made-up")
                    embrace.logMessage("in part", Severity.INFO)
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                assertEquals("system", changeLog.attr("emb.app.state.initial_value_type.screen-automatic"))
                assertNull(changeLog.attr("emb.app.state.initial_value_type.network"))
                val packed = checkNotNull(getSingleLogEnvelope().getLogs { it.body == "in part" }.single().attr(PACKED))
                assertTrue(packed, packed.contains("test~made-up"))
                assertTrue(packed, packed.contains("${KeyedStateDataSource.STATE_NAME}=made-up"))
                assertTrue(packed, packed.contains("network="))
                assertEquals("system", changeLog.changeTo("test", "made-up").attr("emb.app.state.new_value_type"))
                assertNull(changeLog.changeTo(KeyedStateDataSource.STATE_NAME, "made-up").attr("emb.app.state.new_value_type"))
                val leftForeground = changeLog.changeTo("screen-automatic", "Backgrounded")
                assertEquals("system", leftForeground.attr("emb.app.state.new_value_type"))
            },
        )
    }

    @Test
    fun `events keep the reported timestamp and reports dated outside the process lifetime are dropped`() {
        var lateTime = 0L
        var reportedAt = 0L
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    clock.tick(10_000)
                    reportedAt = clock.now()
                    lateTime = reportedAt - 2_000
                    reportTestState("on-time")
                    reportTestState("late", timeMs = lateTime)
                    reportTestState("before the process", timeMs = 1L)
                    reportTestState("after now", timeMs = clock.now() + 1)
                    embrace.logMessage("after refusals", Severity.INFO)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.changeLog()
                val onTime = changeLog.changeTo("test", "on-time")
                val late = changeLog.changeTo("test", "late")
                assertEquals(reportedAt, checkNotNull(onTime.timestampNanos).nanosToMillis())
                assertEquals(lateTime, checkNotNull(late.timestampNanos).nanosToMillis())
                assertEquals(onTime.sequence() + 1, late.sequence())

                val values = checkNotNull(changeLog.events).filter { it.stateName() == "test" }.map { it.attr(NEW_VALUE) }
                assertEquals(listOf("on-time", "late"), values)
                val log = getSingleLogEnvelope().getLogs { it.body == "after refusals" }.single()
                assertEquals("late", unpackStates(checkNotNull(log.attr(PACKED)))["test"])
                assertEquals(late.sequence().toString(), log.attr(SEQ))
                assertEquals("2", part.counted("state_change_time"))
            },
        )
    }

    @Test
    fun `past a state's limit its changes are counted and its value stays right`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    repeat(103) { reportTestState("v$it") }
                    embrace.logMessage("past the limit", Severity.INFO)
                    embrace.startSpan("past the limit")?.stop()
                    reportKeyedState("still listed")
                }
                recordSession {
                    reportTestState("fresh")
                }
            },
            assertAction = {
                val (part, next) = getSessionEnvelopes(2)
                val changeLog = part.changeLog()
                val listed = checkNotNull(changeLog.events).filter { it.stateName() == "test" }
                assertEquals(100, listed.size)
                assertEquals((0 until 100).map { "v$it" }, listed.map { it.attr(NEW_VALUE) })
                assertEquals("100", changeLog.attr("emb.app.state.change_limit.test"))
                assertEquals("3", changeLog.attr("emb.app.state.dropped_count.test"))
                assertEquals("3", changeLog.attr("emb.app.state.dropped_changes"))
                assertEquals("v102", changeLog.attr("emb.app.state.final_value.test"))
                val lastListed = listed.last().sequence()
                assertEquals((lastListed + 3).toString(), changeLog.attr("emb.app.state.final_seq.test"))
                assertNull(changeLog.attr("emb.app.state.global_change_limit"))
                assertNull(changeLog.attr("emb.app.state.truncated"))

                // a state that lost nothing has no count, and its changes go on being listed past the gap
                assertNull(changeLog.attr("emb.app.state.dropped_count.${KeyedStateDataSource.STATE_NAME}"))
                val after = changeLog.changeTo(KeyedStateDataSource.STATE_NAME, "still listed")
                assertEquals(lastListed + 4, after.sequence())

                // beyond the limit, logs keep the real value and a sequence number absent from the list
                val log = getSingleLogEnvelope().getLogs { it.body == "past the limit" }.single()
                assertEquals("v102", unpackStates(checkNotNull(log.attr(PACKED)))["test"])
                assertEquals((lastListed + 3).toString(), log.attr(SEQ))
                assertEquals((lastListed + 3).toString(), part.span("past the limit").attr(SEQ))
                assertEquals("3", part.counted("state_change_limit"))

                // the limit is for one part: the next lists the state's changes again and says nothing of a limit
                val nextLog = next.changeLog()
                assertEquals("fresh", nextLog.changeTo("test", "fresh").attr(NEW_VALUE))
                assertNull(nextLog.attr("emb.app.state.change_limit.test"))
                assertNull(nextLog.attr("emb.app.state.dropped_count.test"))
            },
        )
    }

    @Test
    fun `exceeding the cross-state limit is declared on the change list together with the tally of omitted changes`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    repeat(10_050) { reportKeyedState("v$it") }
                    embrace.logMessage("past the shared limit", Severity.INFO)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.changeLog()
                val events = checkNotNull(changeLog.events)
                assertEquals(10_000, events.size)
                assertEquals("10000", changeLog.attr("emb.app.state.global_change_limit"))
                assertNull(changeLog.attr("emb.app.state.change_limit.${KeyedStateDataSource.STATE_NAME}"))
                val refused = checkNotNull(changeLog.attr("emb.app.state.dropped_changes")).toInt()
                assertEquals(refused.toString(), changeLog.sumOf("emb.app.state.dropped_count.").toString())
                assertTrue(refused >= 50)
                assertEquals("v10049", changeLog.attr("emb.app.state.final_value.${KeyedStateDataSource.STATE_NAME}"))
                val log = getSingleLogEnvelope().getLogs { it.body == "past the shared limit" }.single()
                assertEquals("v10049", unpackStates(checkNotNull(log.attr(PACKED)))[KeyedStateDataSource.STATE_NAME])
                assertTrue(checkNotNull(part.counted("state_global_change_limit")).toInt() >= 50)
            },
        )
    }

    @Test
    fun `between two parts changes are tallied per state for the later part and appear in neither list`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    // three more than the state's limit, so the first part ends with changes it does not list
                    repeat(103) { reportTestState("in first $it") }
                }
                reportTestState("between-1")
                reportTestState("between-2")
                reportTestState("between-2")
                embrace.logMessage("between parts", Severity.INFO)
                recordSession {
                    reportTestState("in second")
                }
                reportTestState("after the last part")
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2).map { it.changeLog() }
                val firstValues = checkNotNull(first.events).map { it.attr(NEW_VALUE) }
                val secondValues = checkNotNull(second.events).map { it.attr(NEW_VALUE) }
                assertTrue(firstValues.contains("in first 0"))
                assertEquals("3", first.attr("emb.app.state.dropped_changes"))
                assertTrue(secondValues.contains("in second"))
                (firstValues + secondValues).let { listed ->
                    assertFalse(listed.any { it?.startsWith("between") == true })
                    // the late change is neither listed nor tallied anywhere
                    assertFalse(listed.contains("after the last part"))
                }

                // a repeated value is not a change, so two were made between the parts
                assertEquals("2", second.attr("emb.app.state.not_in_session_count.test"))
                assertEquals("between-2", second.attr("emb.app.state.initial_value.test"))

                // a log emitted between parts has the current value, and its sequence number does not exceed the next part's opening one
                val log = getSingleLogEnvelope().getLogs { it.body == "between parts" }.single()
                assertEquals("between-2", unpackStates(checkNotNull(log.attr(PACKED)))["test"])
                val opensAt = checkNotNull(second.attr(INITIAL_SEQ)).toLong()
                assertTrue(checkNotNull(log.attr(SEQ)).toLong() <= opensAt)

                // the second part opens where the first closed, once the changes made between them are taken off
                val closedAt = checkNotNull(first.attr(INITIAL_SEQ)).toLong() + checkNotNull(first.events).size +
                    (first.attr("emb.app.state.dropped_changes")?.toLong() ?: 0L)
                assertEquals(closedAt, opensAt - second.sumOf("emb.app.state.not_in_session_count."))
                assertEquals(opensAt + 1, checkNotNull(second.events).first().sequence())

                // both parts are self-contained: all states have an opening value
                listOf("network", "power", "screen-automatic", "test", KeyedStateDataSource.STATE_NAME).forEach { name ->
                    assertNotNull(name, first.attr("emb.app.state.initial_value.$name"))
                    assertNotNull(name, second.attr("emb.app.state.initial_value.$name"))
                }
            },
        )
    }

    @Test
    fun `undeclared and reserved attribute keys are stripped from a change`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val supplied = (1..9).associate { "k$it" to "v$it" } + mapOf(
                        "emb.app.state.new_value" to "forged",
                        "emb.app.state.seq" to "0",
                        "emb.state.custom" to "forged",
                        "undeclared" to "x",
                        "k1" to "w".repeat(2500),
                        // the second spelling of the over-long key, which the state declared after the first
                        KeyedStateDataSource.OVERLONG_KEY_TWIN to "long",
                    )
                    findDataSource<KeyedStateDataSource>().onStateChange("real", clock.now(), supplied)
                }
            },
            assertAction = {
                val event = getSingleSessionEnvelope().changeLog().changeTo(KeyedStateDataSource.STATE_NAME, "real")
                val keys = checkNotNull(event.attributes).mapNotNull { it.key }

                // the two over-long keys are one key once shortened, so together they take one of the seven places
                val shortened = KeyedStateDataSource.OVERLONG_KEY.take(997) + "..."
                assertEquals(listOf(SEQ, NEW_VALUE, shortened) + (1..6).map { "k$it" }, keys)
                assertEquals("long", event.attr(shortened))
                assertEquals("real", event.attr(NEW_VALUE))
                assertEquals("w".repeat(1997) + "...", event.attr("k1"))
                assertEquals("v6", event.attr("k6"))
            },
        )
    }

    @Test
    fun `overlong values are truncated everywhere and unknown state names are ignored`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    reportTestState("l".repeat(2500))
                    embrace.logMessage("long value", Severity.INFO)
                    EmbraceInternalApi.internalInterface.reportState("no-such-state", "value", clock.now())
                    EmbraceInternalApi.internalInterface.reportState("network", "hosted", clock.now())
                    embrace.logMessage("after ignored reports", Severity.INFO)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.changeLog()
                val cut = "l".repeat(1997) + "..."
                assertEquals(1, checkNotNull(changeLog.events).count { it.stateName() == "test" && it.attr(NEW_VALUE) == cut })
                val logs = getSingleLogEnvelope().getLogs { true }
                assertEquals(cut, unpackStates(checkNotNull(logs.single { it.body == "long value" }.attr(PACKED)))["test"])

                // unknown names and states closed to external reports leave no trace
                val after = logs.single { it.body == "after ignored reports" }
                val stamped = unpackStates(checkNotNull(after.attr(PACKED)))
                assertFalse(stamped.containsKey("no-such-state"))
                assertFalse(stamped.containsValue("hosted"))
                assertEquals(logs.single { it.body == "long value" }.attr(SEQ), after.attr(SEQ))
                assertTrue(checkNotNull(changeLog.events).none { it.name == "emb-state-no-such-state" || it.attr(NEW_VALUE) == "hosted" })
                assertTrue(changeLog.stateAttributes().keys.none { it.endsWith(".no-such-state") })
                assertEquals("2", part.counted("state_undeclared_update"))

                // both calls are tallied in the interface usage counters even though neither report was accepted
                assertEquals("2", checkNotNull(part.getSessionPartSpan()).attr("emb.usage.report_state"))
            },
        )
    }

    @Test
    fun `reports through the internal interface update the screen value and the most recent report wins`() {
        var hostedTime = 0L
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    clock.tick(5_000)
                    hostedTime = embrace.getSdkCurrentTimeMs() - 1_000
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "Checkout/{id}", hostedTime)
                    embrace.logMessage("after hosted", Severity.INFO)
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "Product/12345", embrace.getSdkCurrentTimeMs())
                    embrace.logMessage("after second hosted", Severity.INFO)
                    // a report dated after the present is turned down for its time
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "Too/Late", embrace.getSdkCurrentTimeMs() + 1)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.changeLog()
                assertTrue(checkNotNull(changeLog.events).none { it.attr(NEW_VALUE) == "Too/Late" })
                assertEquals("1", part.counted("state_change_time"))
                assertNull(part.counted("state_undeclared_update"))
                val hosted = changeLog.changeTo("screen-automatic", "Checkout/{id}")
                assertEquals(hostedTime, checkNotNull(hosted.timestampNanos).nanosToMillis())
                assertNull(hosted.attr("emb.app.state.new_value_type"))
                val logs = getSingleLogEnvelope().getLogs { true }
                val afterHosted = unpackStates(checkNotNull(logs.single { it.body == "after hosted" }.attr(PACKED)))
                assertEquals("Checkout/{id}", afterHosted["screen-automatic"])

                // screen names are not validated, so one containing an id passes through unchanged
                val withId = unpackStates(checkNotNull(logs.single { it.body == "after second hosted" }.attr(PACKED)))
                assertEquals("Product/12345", withId["screen-automatic"])

                // the native side's own report as the app leaves the foreground then replaces the hosted one
                val screenValues = checkNotNull(changeLog.events)
                    .filter { it.stateName() == "screen-automatic" }
                    .map { it.attr(NEW_VALUE) }
                assertEquals(listOf("Checkout/{id}", "Product/12345", "Backgrounded"), screenValues.takeLast(3))
            },
        )
    }

    @Test
    fun `each part has exactly one change list span, no per-state spans, and per-state keys end in the state name`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    reportTestState("a")
                    // far more spans than a part keeps
                    repeat(1_100) { embrace.startSpan("span-$it")?.stop() }
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val stateSpans = part.findSpansOfType(EmbType.State)
                assertEquals(listOf("emb-states"), stateSpans.map { it.name })
                val changeLog = stateSpans.single()
                assertEquals("true", changeLog.attr("emb.private"))

                // both ids are fixed by the part's id alone: a digest of it, cut to an id's length
                val digest = MessageDigest.getInstance("SHA-256")
                    .digest("states:${checkNotNull(changeLog.attr("emb.session_part_id"))}".toByteArray())
                    .joinToString("") { "%02x".format(it) }
                assertEquals(digest.substring(0, 32), changeLog.traceId)
                assertEquals(digest.substring(32, 48), changeLog.spanId)
                assertEquals("0000000000000000", changeLog.parentSpanId)
                assertNull(changeLog.links)
                assertEquals(Span.Status.UNSET, changeLog.status)
                val partSpan = checkNotNull(part.getSessionPartSpan())
                assertEquals(partSpan.startTimeNanos, changeLog.startTimeNanos)
                assertEquals(partSpan.endTimeNanos, changeLog.endTimeNanos)
                listOf("emb.process_identifier", "emb.session_part_id", "emb.user_session_id").forEach { id ->
                    assertEquals(id, partSpan.attr(id), changeLog.attr(id))
                }
                assertTrue(part.data.spans.orEmpty().count { it.name?.startsWith("span-") == true } < 1_100)

                // each key that holds a state's value or count puts the state's name last, under the stem
                val names = setOf("network", "power", "screen-automatic", "test", "lazy-init", KeyedStateDataSource.STATE_NAME)
                val perState = changeLog.stateAttributes().keys.filter { key -> names.any { key.endsWith(".$it") } }
                assertTrue(perState.isNotEmpty())
                val perStateStems = listOf("initial_value.", "initial_value_type.", "not_in_session_count.")
                perState.forEach { key ->
                    assertTrue(key, names.any { name -> perStateStems.any { key == "emb.app.state.$it$name" } })
                }

                // the older way of capturing the network is still sent beside the states
                val allSpans = part.data.spans.orEmpty() + part.data.spanSnapshots.orEmpty()
                assertTrue(allSpans.any { it.name == "emb-network-status" })
            },
        )
    }

    @Test
    fun `a backdated log records the SDK clock reading at which it was emitted`() {
        var loggedAt = 0L
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    embrace.logMessage("logged now", Severity.INFO)
                    clock.tick(3_000)
                    loggedAt = clock.now()
                    val logger = testRule.services.otelSdkWrapper.sdkLogger
                    logger.emit(
                        body = "given a time",
                        timestamp = (loggedAt - 2_000) * 1_000_000,
                        observedTimestamp = loggedAt * 1_000_000,
                    )
                    // what the record says of when it was made is the app's to fill in, and is not what decides
                    logger.emit(
                        body = "both times an hour old",
                        timestamp = (loggedAt - 3_600_000) * 1_000_000,
                        observedTimestamp = (loggedAt - 3_600_000) * 1_000_000,
                    )
                    // supplying the present moment is still supplying a time
                    logger.emit(
                        body = "timed at the present moment",
                        timestamp = loggedAt * 1_000_000,
                        observedTimestamp = (loggedAt - 5) * 1_000_000,
                    )
                    // and a record whose time nobody set has none to explain
                    logger.emit(body = "no time set")
                    embrace.logMessage("through the SDK's own call", Severity.INFO)
                }
            },
            assertAction = {
                val logs = getSingleLogEnvelope().getLogs { true }
                assertNull(logs.single { it.body == "logged now" }.attr(OBSERVED_TIME))
                val given = logs.single { it.body == "given a time" }
                assertEquals((loggedAt * 1_000_000).toString(), given.attr(OBSERVED_TIME))
                assertEquals((loggedAt - 2_000) * 1_000_000, given.timeUnixNano)
                assertNotNull(given.attr(PACKED))
                val old = logs.single { it.body == "both times an hour old" }
                assertEquals((loggedAt * 1_000_000).toString(), old.attr(OBSERVED_TIME))
                val present = logs.single { it.body == "timed at the present moment" }
                assertEquals((loggedAt * 1_000_000).toString(), present.attr(OBSERVED_TIME))
                assertNull(logs.single { it.body == "no time set" }.attr(OBSERVED_TIME))
                assertNull(logs.single { it.body == "through the SDK's own call" }.attr(OBSERVED_TIME))
            },
        )
    }

    @Test
    fun `the legacy spans for connectivity and power saving are still emitted with the newer model on`() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        val powerManager = Shadows.shadowOf(application.getSystemService(Context.POWER_SERVICE) as PowerManager)
        fun setPowerSaving(on: Boolean) {
            powerManager.setIsPowerSaveMode(on)
            application.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(powerSaveCapture = true)),
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    setPowerSaving(true)
                    clock.tick(1_000)
                    setPowerSaving(false)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val spans = part.data.spans.orEmpty() + part.data.spanSnapshots.orEmpty()
                assertTrue(spans.any { it.name == "emb-network-status" })
                assertTrue(spans.any { it.name == "emb-device-low-power" })

                // the same two conditions are states as well
                val changeLog = part.changeLog()
                val power = checkNotNull(changeLog.events).filter { it.stateName() == "power" }.map { it.attr(NEW_VALUE) }
                assertEquals(listOf("low", "normal"), power.takeLast(2))
                assertNotNull(changeLog.valuesAt(Long.MAX_VALUE)["network"])
            },
        )
    }

    @Test
    fun `a span recorded with its own times is numbered by those times and one older than the values kept gets no number`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    clock.tick(10)
                    reportTestState("a")
                    val atA = clock.now()
                    clock.tick(10)
                    reportTestState("b")
                    val atB = clock.now()
                    clock.tick(10)
                    reportTestState("c")
                    clock.tick(10)
                    embrace.recordCompletedSpan("from a to b", atA + 5, atB + 5)
                    embrace.recordCompletedSpan("at the moment of b", atB, atB + 1)
                    embrace.recordCompletedSpan("within a", atA + 1, atA + 2)

                    // more changes than there are sets of recent values kept
                    repeat(64) {
                        reportKeyedState("k$it")
                        clock.tick(1)
                    }
                    embrace.recordCompletedSpan("too long ago", atA + 5, clock.now())
                    embrace.recordCompletedSpan("recent", clock.now() - 10, clock.now())
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.changeLog()
                val a = changeLog.changeTo("test", "a").sequence().toString()
                val b = changeLog.changeTo("test", "b").sequence().toString()

                with(part.span("from a to b")) {
                    assertEquals(a, attr(SEQ))
                    assertEquals(b, attr(END_SEQ))
                }
                // a span that starts in the very millisecond of a change starts after it
                with(part.span("at the moment of b")) {
                    assertEquals(b, attr(SEQ))
                    assertNull(attr(END_SEQ))
                }
                with(part.span("within a")) {
                    assertEquals(a, attr(SEQ))
                    assertNull(attr(END_SEQ))
                }
                // nothing is guessed for a start further back than the values kept, and such a span gets no end either
                with(part.span("too long ago")) {
                    assertTrue(stateAttributes().isEmpty())
                }
                with(part.span("recent")) {
                    val started = checkNotNull(attr(SEQ)).toLong()
                    // the change made ten milliseconds before the last tick, in the very millisecond the span starts
                    assertEquals("k54", changeLog.valuesAt(started)[KeyedStateDataSource.STATE_NAME])
                    assertEquals(changeLog.changeTo(KeyedStateDataSource.STATE_NAME, "k63").sequence().toString(), attr(END_SEQ))
                }
            },
        )
    }

    @Test
    fun `drops declared by an instrumentation are added to its state's tally and to nothing else`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    reportTestState("a")
                    reportTestState("b", droppedChanges = 4)
                    // a repeat still delivers the drops it declares
                    reportTestState("b", droppedChanges = 2)
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                assertEquals("6", changeLog.attr("emb.app.state.dropped_count.test"))
                assertEquals(listOf("a", "b"), checkNotNull(changeLog.events).filter { it.stateName() == "test" }.map { it.attr(NEW_VALUE) })

                // no limit was involved, so nothing says one was, and no numbered change is missing from the list
                assertNull(changeLog.attr("emb.app.state.dropped_changes"))
                assertNull(changeLog.attr("emb.app.state.change_limit.test"))
                assertNull(changeLog.attr("emb.app.state.final_value.test"))
            },
        )
    }

    @Test
    fun `the rollout code for the newer model is in the envelope only during a partial rollout on a device that runs it`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(pctStateV2 = ALMOST_EVERY_DEVICE),
            testCaseAction = { recordSession { } },
            assertAction = {
                assertTrue(testRule.services.configService.stateV2Enabled)
                val part = getSingleSessionEnvelope()
                assertNotNull(part.changeLogOrNull())
                assertTrue(checkNotNull(part.resource).rolloutCodes().contains("ast"))
            },
        )
    }

    @Test
    fun `the rollout code is absent once the newer model is on for every device`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = { recordSession { } },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertNotNull(part.changeLogOrNull())
                assertFalse(checkNotNull(part.resource).rolloutCodes().contains("ast"))
            },
        )
    }

    @Test
    fun `state updates are observable on the event bus`() {
        val seen = ArrayList<String>()
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                testRule.services.eventBus.addHandler(StateUpdate.KEY) { seen.add("${it.declaration.name}=${it.value}") }
                recordSession {
                    reportTestState("a")
                    reportTestState("a")
                    reportTestState("b")
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "Hosted", clock.now())
                    reportKeyedState("c")
                }
            },
            assertAction = {
                val events = checkNotNull(getSingleSessionEnvelope().changeLog().events)
                val listed = events.map { "${it.stateName()}=${it.attr(NEW_VALUE)}" }
                val made = listOf("test=a", "test=b", "screen-automatic=Hosted", "${KeyedStateDataSource.STATE_NAME}=c")
                assertEquals(made, seen.filter { it in made })

                // nothing is listed that did not travel that way
                assertEquals(listed, seen.takeLast(listed.size))
            },
        )
    }

    @Test
    fun `reporting a change and changing the part leave every write to the worker`() {
        testRule.runTest(
            instrumentedConfig = FakeInstrumentedConfig(enabledFeatures = FakeEnabledFeatureConfig(bgActivityCapture = true)),
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                val worker = testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker)
                lateinit var foldersWhileHeld: List<File>
                var sizeWhileHeld = 0L
                lateinit var journal: File
                recordSession {
                    reportTestState("written")
                    foldersWhileHeld = testRule.sessionPartDirs()
                    journal = File(foldersWhileHeld.last(), "state_journal.pb")
                    sizeWhileHeld = journal.length()
                    assertTrue(sizeWhileHeld > 0)

                    // from here on nothing the worker is given runs
                    worker.blockingMode = true
                    repeat(50) { reportTestState("held-$it") }
                    assertEquals(sizeWhileHeld, journal.length())
                    embrace.logMessage("while held", Severity.INFO)
                }

                // the part has ended and the next has begun, and neither has touched the device
                assertEquals(foldersWhileHeld, testRule.sessionPartDirs())
                assertEquals(sizeWhileHeld, journal.length())
                reportTestState("in the next part")

                worker.blockingMode = false
                worker.runCurrentlyBlocked()
                val next = testRule.sessionPartDirs().single()
                assertTrue(next !in foldersWhileHeld)
                assertTrue(File(next, "state_journal.pb").length() > 0)
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val values = checkNotNull(changeLog.events).filter { it.stateName() == "test" }.map { it.attr(NEW_VALUE) }
                assertEquals(listOf("written") + List(50) { "held-$it" }, values)

                // what was reported while the worker was held was on the log made then
                val log = getSingleLogEnvelope().getLogs { it.body == "while held" }.single()
                assertEquals("held-49", unpackStates(checkNotNull(log.attr(PACKED)))["test"])
            },
        )
    }

    @Test
    fun `unusable text from the hosted side is counted separately and leaves the state as it was`() {
        val name = KeyedStateDataSource.STATE_NAME
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    val now = embrace.getSdkCurrentTimeMs()
                    EmbraceInternalApi.internalInterface.reportState(name, "usable", now)
                    EmbraceInternalApi.internalInterface.reportState(name, KeyedStateDataSource.UNUSABLE_HOSTED_TEXT, now)
                    // a time after the present on top of it: the text is still what it is turned down for
                    EmbraceInternalApi.internalInterface.reportState(name, KeyedStateDataSource.UNUSABLE_HOSTED_TEXT, now + 1)
                    embrace.logMessage("after the reports", Severity.INFO)
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val listed = checkNotNull(part.changeLog().events).filter { it.stateName() == name }.map { it.attr(NEW_VALUE) }
                assertEquals("usable", listed.last())
                assertTrue(listed.none { it == KeyedStateDataSource.UNUSABLE_HOSTED_TEXT })
                assertEquals("2", part.counted("state_hosted_value"))
                assertNull(part.counted("state_undeclared_update"))
                assertNull(part.counted("state_change_time"))

                val log = getSingleLogEnvelope().getLogs { it.body == "after the reports" }.single()
                assertEquals("usable", unpackStates(checkNotNull(log.attr(PACKED)))[name])
            },
        )
    }

    private fun EnvelopeResource.rolloutCodes(): List<String> = extras["pct_rollouts"].orEmpty().split(";")

    private fun EmbraceActionInterface.reportKeyedState(value: Any) {
        findDataSource<KeyedStateDataSource>().onStateChange(value, clock.now())
    }

    private fun Envelope<SessionPartPayload>.span(name: String): Span = checkNotNull(data.spans).single { it.name == name }

    private fun Span.changeTo(state: String, value: String) =
        checkNotNull(events).single { it.stateName() == state && it.attr(NEW_VALUE) == value }

    private fun Span.sumOf(prefix: String): Long =
        attributes.orEmpty().filter { it.key?.startsWith(prefix) == true }.sumOf { checkNotNull(it.data).toLong() }

    /**
     * How many times the SDK counted [name] in its own telemetry during the part.
     */
    private fun Envelope<SessionPartPayload>.counted(name: String): String? =
        getSessionPartSpan()?.attr("emb.private.applied_limit.$name.drop")

    private companion object {
        const val ALMOST_EVERY_DEVICE = 99.99f
        const val STEM = "emb.app.state."
        const val PACKED = "emb.app.state.packed"
        const val SEQ = "emb.app.state.seq"
        const val END_SEQ = "emb.app.state.end_seq"
        const val NEW_VALUE = "emb.app.state.new_value"
        const val INITIAL_SEQ = "emb.app.state.initial_seq"
        const val OBSERVED_TIME = "emb.observed_time_unix_nano"
    }
}
