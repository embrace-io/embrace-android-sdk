package io.embrace.android.embracesdk.testcases.features

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpanByName
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.assertions.getLogs
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.arch.datasource.StateUpdate
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectivityStatus
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.toStringMap
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Verifies what a session part delivers of state when state is journaled: one span that lists every change in one
 * order, a stamp on each log and two numbers on each span that point into it.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
internal class AppStateCaptureFeatureTest(otelSdkMode: OtelSdkMode) {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(otelSdkMode) { appStateSetup() }

    private val networkCaptured = FakeInstrumentedConfig(
        enabledFeatures = FakeEnabledFeatureConfig(networkConnectivityCapture = true),
    )

    @Test
    fun `a session part lists all changes in a single order, and every log and span references a position in that list`() {
        testRule.runTest(
            instrumentedConfig = networkCaptured,
            persistedRemoteConfig = appStateConfig(),
            testCaseAction = {
                recordSession {
                    reportTestState("a")
                    embrace.logInfo("after-a")
                    val span = embrace.startSpan("across-changes")
                    clock.tick(1)
                    simulateConnectivityChange(ConnectivityStatus.None)
                    embrace.logInfo("between-two-changes")
                    clock.tick(1)
                    reportTestState("b")
                    embrace.logInfo("after-b")
                    span.stop()
                    embrace.startSpan("quiet").stop()

                    // nothing is delivered while there is no connection
                    simulateConnectivityChange(ConnectivityStatus.Wifi(true))
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.changeLog()

                // one span for every state, of the type state spans have, kept from the app, and no span for each state
                assertEquals("state", changeLog.attr("emb.type"))
                assertEquals("true", changeLog.attr("emb.private"))
                assertEquals(listOf(CHANGE_LOG_NAME), part.findSpansOfType(EmbType.State).map(Span::name))
                val sessionSpan = part.findSessionPartSpan()
                assertEquals(sessionSpan.startTimeNanos, changeLog.startTimeNanos)
                assertEquals(sessionSpan.endTimeNanos, changeLog.endTimeNanos)
                assertEquals(Span.Status.UNSET, changeLog.status)
                assertNull(changeLog.attr(TRUNCATED))
                listOf("emb.process_identifier", "emb.session_part_id", "emb.user_session_id").forEach {
                    assertEquals(sessionSpan.attr(it), changeLog.attr(it))
                }

                // every change has a number no other has, and the list is in the order of the numbers
                val numbers = changeLog.changes().map { it.seq() }
                assertEquals(numbers.sorted().distinct(), numbers)
                assertTrue(changeLog.changes().all { checkNotNull(it.name).startsWith(CHANGE_EVENT_PREFIX) })

                // the change log is self-contained: its initial values are the snapshot at the initial sequence number
                val openedAt = checkNotNull(changeLog.attr(INITIAL_SEQ)).toLong()
                assertEquals("UNKNOWN", changeLog.attr(INITIAL_VALUE + TEST_STATE))
                assertTrue(numbers.all { it > openedAt })

                val changeToA = changeLog.changeTo(TEST_STATE, "a")
                val changeToB = changeLog.changeTo(TEST_STATE, "b")
                val networkLost = changeLog.changeTo("network", "none")
                assertTrue(changeToA.seq() < networkLost.seq() && networkLost.seq() < changeToB.seq())

                // a log carries one packed attribute and the number, and its values are what the list leads to there
                val logs = getSingleLogEnvelope()
                val afterA = logs.getLogs { it.body == "after-a" }.single()
                val between = logs.getLogs { it.body == "between-two-changes" }.single()
                val afterB = logs.getLogs { it.body == "after-b" }.single()
                listOf(afterA, between, afterB).forEach { log ->
                    assertEquals(setOf(PACKED, SEQ), log.stateKeys())
                    assertEquals(changeLog.valuesAt(log.seq()), unpack(checkNotNull(log.attr(PACKED))))
                }
                assertEquals(changeToA.seq(), afterA.seq())
                assertEquals("a", unpack(checkNotNull(afterA.attr(PACKED)))[TEST_STATE])
                assertEquals(networkLost.seq(), between.seq())
                assertEquals(changeToB.seq(), afterB.seq())
                assertEquals("b", unpack(checkNotNull(afterB.attr(PACKED)))[TEST_STATE])

                // spans get a start sequence number, plus an end sequence number only if a state changed during the
                // span, and never any values
                val across = part.findSpanByName("across-changes")
                assertEquals(changeToA.seq().toString(), across.attr(SEQ))
                assertEquals(changeToB.seq().toString(), across.attr(END_SEQ))
                val quiet = part.findSpanByName("quiet")
                assertEquals(changeToB.seq().toString(), quiet.attr(SEQ))
                assertNull(quiet.attr(END_SEQ))
                assertEquals(setOf(SEQ, END_SEQ), across.stateKeys())

                part.assertOnlyKnownStateKeys()
            },
        )
    }

    @Test
    fun `a part that starts while every state is still unset has an initial sequence of zero and lists each first value`() {
        testRule.runTest(
            instrumentedConfig = networkCaptured,
            persistedRemoteConfig = appStateConfig(),
            testCaseAction = {
                embrace.logInfo("in-first-part")
                recordSession()
            },
            assertAction = {
                // the first part of the process starts before any state's instrumentation has
                val first = getSessionEnvelopes(1, ProcessState.BACKGROUND).first()
                val changeLog = first.changeLog()
                assertEquals("0", changeLog.attr(INITIAL_SEQ))
                assertTrue(changeLog.attributes.orEmpty().none { checkNotNull(it.key).startsWith(INITIAL_VALUE) })
                assertEquals(1L, changeLog.changes().first().seq())
                assertNull(first.findSessionPartSpan().attr(SEQ))

                // the initial value is set when instrumentation starts, and appears in the part's change list
                assertEquals("UNKNOWN", changeLog.changes(TEST_STATE).first().attr(NEW_VALUE))
                assertEquals("unknown", changeLog.changes("network").first().attr(NEW_VALUE))
                assertNull(changeLog.changes("network").first().attr("emb.app.state.new_value_type"))

                // power state reports its mode immediately after reading it, not just when it becomes low
                assertEquals(listOf("unknown", "normal"), changeLog.changes("power").map { it.attr(NEW_VALUE) })

                // the screen's placeholder is an SDK-generated value, and it is flagged wherever it is written
                val screen = changeLog.changes("screen-automatic").first()
                assertEquals("Initializing", screen.attr(NEW_VALUE))
                assertEquals("system", screen.attr("emb.app.state.new_value_type"))
                val log = getSingleLogEnvelope().getLogs { it.body == "in-first-part" }.single()
                val packed = checkNotNull(log.attr(PACKED))
                assertTrue(packed, packed.split(";").single { it.startsWith("screen-automatic") }.startsWith("screen-automatic~"))
                assertTrue(packed, packed.split(";").single { it.startsWith("network") }.startsWith("network="))
                assertEquals(changeLog.valuesAt(log.seq()), unpack(packed))
            },
        )
    }

    @Test
    fun `changes recorded while no session is open are counted toward the next part and not listed in any`() {
        testRule.runTest(
            persistedRemoteConfig = appStateConfig(backgroundActivity = false),
            testCaseAction = {
                recordSession {
                    reportTestState("in-first")
                }
                reportTestState("between-1")
                reportTestState("between-2")
                reportTestState("between-3")
                embrace.logInfo("with-no-part")
                recordSession {
                    reportTestState("in-second")
                }
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2).map { it.changeLog() }

                // a process that starts with no part counts each state's first value for its first part
                assertEquals("1", first.attr(NOT_IN_SESSION_COUNT + TEST_STATE))
                assertEquals("UNKNOWN", first.attr(INITIAL_VALUE + TEST_STATE))
                assertEquals(listOf("in-first"), first.changes(TEST_STATE).map { it.attr(NEW_VALUE) })

                // the changes between the parts are events of neither, and the next part says how many there were
                assertEquals("3", second.attr(NOT_IN_SESSION_COUNT + TEST_STATE))
                assertEquals("between-3", second.attr(INITIAL_VALUE + TEST_STATE))
                assertEquals(listOf("in-second"), second.changes(TEST_STATE).map { it.attr(NEW_VALUE) })
                val secondOpenedAt = checkNotNull(second.attr(INITIAL_SEQ)).toLong()
                assertTrue(second.changes().all { it.seq() > secondOpenedAt })

                // a log made with no part carries the values those changes left, at a number the next part opens at or above
                val log = getLogEnvelopes(1).single().getLogs { it.body == "with-no-part" }.single()
                assertEquals("between-3", unpack(checkNotNull(log.attr(PACKED)))[TEST_STATE])
                assertTrue(log.seq() <= secondOpenedAt)

                // the parts chain: where the second opens, less what was made with no part, is where the first closed
                val firstClosedAt = checkNotNull(first.attr(INITIAL_SEQ)).toLong() + first.changes().size +
                    (first.attr("emb.app.state.dropped_changes")?.toLong() ?: 0L)
                assertEquals(firstClosedAt, secondOpenedAt - second.notInSessionTotal())
            },
        )
    }

    @Test
    fun `past a state's limit its changes are counted, the limit is stated and every value stays right`() {
        var lastListed = 0L
        testRule.runTest(
            persistedRemoteConfig = appStateConfig(backgroundActivity = false),
            testCaseAction = {
                recordSession {
                    repeat(CHANGES_PAST_LIMIT) { reportTestState("v$it") }
                    embrace.logInfo("past-the-limit")
                    embrace.startSpan("past-the-limit").stop()
                }
                recordSession {
                    reportTestState("next-part")
                }
            },
            assertAction = {
                val envelopes = getSessionEnvelopes(2)
                val changeLog = envelopes[0].changeLog()

                // the state's limit of them is listed, and the rest are counted for the state and for the part
                val listed = changeLog.changes(TEST_STATE)
                assertEquals(TEST_STATE_LIMIT, listed.size)
                assertEquals("v${TEST_STATE_LIMIT - 1}", listed.last().attr(NEW_VALUE))
                lastListed = listed.last().seq()
                val refused = CHANGES_PAST_LIMIT - TEST_STATE_LIMIT
                assertEquals(TEST_STATE_LIMIT.toString(), changeLog.attr("emb.app.state.change_limit.$TEST_STATE"))
                assertEquals(refused.toString(), changeLog.attr("emb.app.state.dropped_count.$TEST_STATE"))
                assertEquals(refused.toString(), changeLog.attr("emb.app.state.dropped_changes"))
                assertNull(changeLog.attr("emb.app.state.global_change_limit"))
                assertNull(changeLog.attr(TRUNCATED))

                // the final value of the state is recorded together with its last sequence number in the part
                val lastValue = "v${CHANGES_PAST_LIMIT - 1}"
                assertEquals(lastValue, changeLog.attr("emb.app.state.final_value.$TEST_STATE"))
                assertEquals((lastListed + refused).toString(), changeLog.attr("emb.app.state.final_seq.$TEST_STATE"))

                // a log emitted after the limit is hit still gets the state's real value, with a sequence number that is
                // absent from the list
                val log = getLogEnvelopes(1).single().getLogs { it.body == "past-the-limit" }.single()
                assertEquals(lastValue, unpack(checkNotNull(log.attr(PACKED)))[TEST_STATE])
                assertEquals(lastListed + refused, log.seq())
                assertEquals((lastListed + refused).toString(), envelopes[0].findSpanByName("past-the-limit").attr(SEQ))

                // the limit is for a part: the next one lists the state's changes again and opens with its true value
                val next = envelopes[1].changeLog()
                assertEquals(lastValue, next.attr(INITIAL_VALUE + TEST_STATE))
                assertEquals(listOf("next-part"), next.changes(TEST_STATE).map { it.attr(NEW_VALUE) })
                assertNull(next.attr("emb.app.state.dropped_count.$TEST_STATE"))
            },
        )
    }

    @Test
    fun `a change retains the reporter's timestamp and is ordered by when it was recorded`() {
        var firstTimeMs = 0L
        var lateTimeMs = 0L
        testRule.runTest(
            persistedRemoteConfig = appStateConfig(),
            testCaseAction = {
                recordSession {
                    firstTimeMs = clock.now()
                    reportTestState("on-time", firstTimeMs)
                    clock.tick(10)
                    lateTimeMs = firstTimeMs - 3
                    reportTestState("reported-late", lateTimeMs)
                    reportTestState("after-now", clock.now() + 1)
                    reportTestState("before-the-process", 1L)
                    embrace.logInfo("after-reports")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val onTime = changeLog.changeTo(TEST_STATE, "on-time")
                val late = changeLog.changeTo(TEST_STATE, "reported-late")
                assertEquals(firstTimeMs, onTime.timeMs())
                assertEquals(lateTimeMs, late.timeMs())
                assertTrue(late.seq() > onTime.seq())

                // a time the SDK's clock cannot have seen changes nothing: no event, and the value stays as it was
                assertTrue(changeLog.changes(TEST_STATE).none { it.attr(NEW_VALUE) in setOf("after-now", "before-the-process") })
                val log = getSingleLogEnvelope().getLogs { it.body == "after-reports" }.single()
                assertEquals("reported-late", unpack(checkNotNull(log.attr(PACKED)))[TEST_STATE])
                assertEquals(late.seq(), log.seq())
            },
        )
    }

    @Test
    fun `a change keeps only its state's declared attributes, and values beyond the length limit are truncated`() {
        testRule.runTest(
            persistedRemoteConfig = appStateConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange(
                        newState = "with-attributes",
                        transitionTimeMs = clock.now(),
                        transitionAttributes = mapOf(
                            "undeclared" to "dropped",
                            NEW_VALUE to "not-the-value",
                            "emb.state.new_value" to "nor-this",
                        ),
                    )
                    reportTestState("x".repeat(LONG_VALUE_LENGTH))
                    embrace.logInfo("after-long-value")
                    reportTestState("x".repeat(LONG_VALUE_LENGTH) + "y")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()
                val event = changeLog.changeTo(TEST_STATE, "with-attributes")
                assertEquals(setOf(SEQ, NEW_VALUE), event.attributes.orEmpty().mapNotNull { it.key }.toSet())

                // truncation happens before listing or stamping, so a value differing only after the cut counts as a repeat
                val cut = "x".repeat(CUT_LENGTH) + "..."
                assertEquals(1, changeLog.changes(TEST_STATE).count { it.attr(NEW_VALUE) == cut })
                assertEquals(cut, changeLog.changes(TEST_STATE).last().attr(NEW_VALUE))
                val log = getSingleLogEnvelope().getLogs { it.body == "after-long-value" }.single()
                assertEquals(cut, unpack(checkNotNull(log.attr(PACKED)))[TEST_STATE])
            },
        )
    }

    @Test
    fun `a hosted layer reports into a state the SDK defines and every update travels on the event bus`() {
        val updates = CopyOnWriteArrayList<StateUpdate>()
        var hostedTimeMs = 0L
        testRule.runTest(
            persistedRemoteConfig = appStateConfig(),
            testCaseAction = {
                eventBus.addHandler(StateUpdate.KEY) { updates.add(it) }
                recordSession {
                    val hosted = EmbraceInternalApi.internalInterface
                    val reportedAtMs = hosted.getSdkCurrentTimeMs()
                    hostedTimeMs = reportedAtMs
                    assertEquals(clock.now(), reportedAtMs)
                    clock.tick(5)
                    hosted.reportState(TEST_STATE, "hosted-screen", reportedAtMs)
                    hosted.reportState("no-such-state", "ignored", reportedAtMs)
                    embrace.logInfo("after-hosted")
                    reportTestState("native-after-hosted")
                    hosted.reportState(TEST_STATE, "hosted-again", hosted.getSdkCurrentTimeMs())
                    embrace.logInfo("after-hosted-again")
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.changeLog()
                val listed = changeLog.changes(TEST_STATE).map { checkNotNull(it.attr(NEW_VALUE)) }
                assertEquals(listOf("hosted-screen", "native-after-hosted", "hosted-again"), listed)
                assertTrue(part.allAttributeKeys().none { it.endsWith(".no-such-state") })
                assertTrue(changeLog.changes().none { it.stateName() == "no-such-state" })

                // the change is listed at the time the hosted layer read from the SDK's clock, not when it arrived
                assertEquals(hostedTimeMs, changeLog.changeTo(TEST_STATE, "hosted-screen").timeMs())

                // the most recent report wins, regardless of its origin
                val logs = getSingleLogEnvelope()
                val afterHosted = logs.getLogs { it.body == "after-hosted" }.single()
                assertEquals("hosted-screen", unpack(checkNotNull(afterHosted.attr(PACKED)))[TEST_STATE])
                val afterAgain = logs.getLogs { it.body == "after-hosted-again" }.single()
                assertEquals("hosted-again", unpack(checkNotNull(afterAgain.attr(PACKED)))[TEST_STATE])

                // the event bus saw every update the data source made, in the order the list has them
                assertEquals(listed, updates.filter { it.name == TEST_STATE }.map { it.value.text }.takeLast(listed.size))
            },
        )
    }

    @Test
    fun `changes reported concurrently from multiple threads are all listed, each with a unique sequence number`() {
        testRule.runTest(
            instrumentedConfig = networkCaptured,
            persistedRemoteConfig = appStateConfig(),
            testCaseAction = {
                recordSession {
                    val start = CountDownLatch(1)
                    val reporters = (0 until REPORTING_THREADS).map { reporter ->
                        thread {
                            start.await()
                            repeat(CHANGES_PER_THREAD) { change ->
                                if (reporter == 0) {
                                    val status = if (change % 2 == 0) ConnectivityStatus.None else ConnectivityStatus.Wifi(true)
                                    simulateConnectivityChange(status)
                                } else {
                                    findDataSource<TestStateDataSource>().onStateChange("t$reporter-$change", clock.now())
                                }
                                embrace.logInfo("log-$reporter-$change")
                            }
                        }
                    }
                    start.countDown()
                    reporters.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().changeLog()

                // no number is used twice, and the list is in the order of the numbers
                val numbers = changeLog.changes().map { it.seq() }
                assertEquals(numbers.sorted().distinct(), numbers)
                assertEquals((REPORTING_THREADS - 1) * CHANGES_PER_THREAD, changeLog.changes(TEST_STATE).size)
                assertEquals(CHANGES_PER_THREAD, changeLog.changes("network").size)

                // stamps are never torn across changes: each log's values must equal the list's state at that log's
                // sequence number
                val logs = getLogEnvelopes(1).single().getLogs { it.body.orEmpty().startsWith("log-") }
                assertEquals(REPORTING_THREADS * CHANGES_PER_THREAD, logs.size)
                logs.forEach { log ->
                    assertEquals(changeLog.valuesAt(log.seq()), unpack(checkNotNull(log.attr(PACKED))))
                }
            },
        )
    }

    @Test
    fun `nothing of state journaling is sent while it is switched off`() {
        assertNothingOfJournalingSent(appStateConfig(journaling = false), stateSpansExpected = true)
    }

    @Test
    fun `no journaled state data is sent when multi-file session part persistence is off`() {
        assertNothingOfJournalingSent(appStateConfig(multiFile = false), stateSpansExpected = true)
    }

    @Test
    fun `nothing of state is sent at all where state capture itself is off`() {
        assertNothingOfJournalingSent(appStateConfig(stateCapture = 0f), stateSpansExpected = false)
    }

    /**
     * Records a session part under [config] and asserts it is what is sent today: no change log, no key under the stem
     * journaling uses, and a span and a log attribute for each state where [stateSpansExpected].
     */
    private fun assertNothingOfJournalingSent(config: RemoteConfig, stateSpansExpected: Boolean) {
        testRule.runTest(
            persistedRemoteConfig = config,
            testCaseAction = {
                recordSession {
                    if (stateSpansExpected) {
                        reportTestState("a")
                    }
                    embrace.logInfo("a-log")
                    embrace.startSpan("a-span").stop()
                }
            },
            assertAction = {
                val part = getSessionEnvelopes(1).single()
                assertEquals(0, part.changeLogs().size)
                assertTrue(part.allAttributeKeys().none { it.startsWith(STATE_STEM) })
                assertEquals(stateSpansExpected, part.findSpansOfType(EmbType.State).any { it.name == "emb-state-test" })
                val log = getLogEnvelopes(1).single().getLogs { it.body == "a-log" }.single()
                assertTrue(log.stateKeys().isEmpty())
                assertEquals(stateSpansExpected, log.attr("emb.state.test") == "a")
                assertEquals(0L, journalBytes())
            },
            otelExportAssertion = {
                val exported = awaitLogs(1) { it.bodyValue?.asString() == "a-log" }.single()
                assertTrue(exported.attributes.toStringMap().keys.none { it.startsWith(STATE_STEM) })
                val span = awaitSpans(1) { it.name == "a-span" }.single()
                assertTrue(span.attributes.toStringMap().keys.none { it.startsWith(STATE_STEM) })
            },
        )
    }

    @Test
    fun `a change is on the next log and span while its write is held back`() {
        var journalBytesWhileHeld = -1L
        var journalBytesAfter = -1L
        testRule.runTest(
            persistedRemoteConfig = appStateConfig(),
            testCaseAction = {
                recordSession {
                    val persistence = testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker)
                    reportTestState("written")
                    val before = journalBytes()
                    persistence.blockingMode = true
                    reportTestState("held")
                    embrace.logInfo("while-held")
                    embrace.startSpan("while-held").stop()
                    journalBytesWhileHeld = journalBytes() - before
                    persistence.blockingMode = false
                    persistence.runCurrentlyBlocked()
                    journalBytesAfter = journalBytes() - before
                }
            },
            assertAction = {
                // reporting the change wrote nothing: the journal grew only once its worker ran
                assertEquals(0L, journalBytesWhileHeld)
                assertTrue(journalBytesAfter > 0L)

                val part = getSingleSessionEnvelope()
                val held = part.changeLog().changeTo(TEST_STATE, "held")
                val log = getSingleLogEnvelope().getLogs { it.body == "while-held" }.single()
                assertEquals("held", unpack(checkNotNull(log.attr(PACKED)))[TEST_STATE])
                assertEquals(held.seq(), log.seq())
                assertEquals(held.seq().toString(), part.findSpanByName("while-held").attr(SEQ))
            },
        )
    }

    private fun EmbraceActionInterface.reportTestState(value: String, timeMs: Long = clock.now()) {
        findDataSource<TestStateDataSource>().onStateChange(value, timeMs)
    }

    /**
     * The size of every state journal on the device.
     */
    private fun journalBytes(): Long = stateJournalFiles().sumOf { it.length() }

    private fun Log.seq(): Long = checkNotNull(attr(SEQ)).toLong()

    private fun Log.stateKeys(): Set<String> =
        attributes.orEmpty().mapNotNull { it.key }.filter { it.startsWith(STATE_STEM) }.toSet()

    private fun Span.stateKeys(): Set<String> =
        attributes.orEmpty().mapNotNull { it.key }.filter { it.startsWith(STATE_STEM) }.toSet()

    private fun Span.notInSessionTotal(): Long =
        attributes.orEmpty().filter { checkNotNull(it.key).startsWith(NOT_IN_SESSION_COUNT) }.sumOf { checkNotNull(it.data).toLong() }

    /**
     * Every key under the stem state uses is one of the known ones, with a state's name always last, and every value is
     * text.
     */
    private fun Envelope<SessionPartPayload>.assertOnlyKnownStateKeys() {
        val fixed = setOf(
            SEQ,
            END_SEQ,
            NEW_VALUE,
            INITIAL_SEQ,
            TRUNCATED,
            "emb.app.state.new_value_type",
            "emb.app.state.dropped_changes",
            "emb.app.state.global_change_limit",
        )
        val withStateNameLast = listOf(
            INITIAL_VALUE,
            NOT_IN_SESSION_COUNT,
            "emb.app.state.initial_value_type.",
            "emb.app.state.dropped_count.",
            "emb.app.state.change_limit.",
            "emb.app.state.final_value.",
            "emb.app.state.final_value_type.",
            "emb.app.state.final_seq.",
        )
        val states = setOf(TEST_STATE, "lazy-init", "network", "power", "screen-automatic")
        allAttributeKeys().filter { it.startsWith(STATE_STEM) }.forEach { key ->
            val known = key in fixed || withStateNameLast.any { key.startsWith(it) && key.removePrefix(it) in states }
            assertTrue("unexpected key $key", known)
        }
    }

    internal companion object {
        private const val TEST_STATE_LIMIT = 100
        private const val CHANGES_PAST_LIMIT = 105
        private const val LONG_VALUE_LENGTH = 2_500
        private const val CUT_LENGTH = 1_997
        private const val REPORTING_THREADS = 4
        private const val CHANGES_PER_THREAD = 10

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }
}
