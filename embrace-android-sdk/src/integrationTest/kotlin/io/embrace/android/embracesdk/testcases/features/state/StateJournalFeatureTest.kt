package io.embrace.android.embracesdk.testcases.features.state

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.assertions.findSpansOfType
import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateValue
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.capture.connectivity.ConnectivityStatus
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSourceImpl
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.testframework.ConfigurableStateDataSource
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import io.embrace.android.embracesdk.testframework.assertions.attribute
import io.embrace.android.embracesdk.testframework.assertions.changesOf
import io.embrace.android.embracesdk.testframework.assertions.findChangeLog
import io.embrace.android.embracesdk.testframework.assertions.generatedIn
import io.embrace.android.embracesdk.testframework.assertions.journaledRemoteConfig
import io.embrace.android.embracesdk.testframework.assertions.packedValues
import io.embrace.android.embracesdk.testframework.assertions.sequence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * What Embrace's payloads carry of state where state changes are journaled, on the whole SDK.
 */
@RunWith(AndroidJUnit4::class)
internal class StateJournalFeatureTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(workersToFake = inlineWorkers).apply {
            inlineWorkers.forEach { getFakedWorkerExecutor(it).blockingMode = false }
        }
    }

    @Test
    fun `a change shows in the next log, the next span and the next part's opening values`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession {
                    test.onStateChange("first", clock.now())
                    embrace.logInfo("after first")
                    clock.tick(5)
                    val span = checkNotNull(embrace.startSpan("during"))
                    clock.tick(5)
                    test.onStateChange("second", clock.now())
                    clock.tick(5)
                    span.stop()
                }
                recordSession()
            },
            assertAction = {
                val parts = getSessionEnvelopes(2)
                val changeLog = parts[0].findChangeLog()
                val changes = changeLog.changesOf("test")
                assertEquals(listOf("first", "second"), changes.map { it.attribute(StateAttributes.NEW_VALUE) })
                val (first, second) = changes.map { it.sequence() }
                assertTrue(second > first)

                // one such span, placed after every other span of the part
                assertEquals(1, parts[0].findSpansByName(StateAttributes.CHANGE_LOG_SPAN_NAME).size)
                assertEquals(StateAttributes.CHANGE_LOG_SPAN_NAME, parts[0].data.spans?.last()?.name)
                assertEquals(Span.Status.UNSET, changeLog.status)
                assertNull(changeLog.attribute(StateAttributes.TRUNCATED))

                val log = getSingleLogEnvelope().getLastLog()
                assertEquals("first", log.packedValues()["test"])
                assertEquals(first.toString(), log.attribute(StateAttributes.SEQUENCE))
                assertFalse(log.generatedIn("test"))

                val span = parts[0].findSpansByName("during").single()
                assertEquals(first.toString(), span.attribute(StateAttributes.SEQUENCE))
                assertEquals(second.toString(), span.attribute(StateAttributes.END_SEQUENCE))

                val nextChangeLog = parts[1].findChangeLog()
                assertEquals("second", nextChangeLog.attribute(StateAttributes.INITIAL_VALUE_PREFIX + "test"))
                assertTrue(checkNotNull(nextChangeLog.attribute(StateAttributes.INITIAL_SEQUENCE)).toLong() >= second)
            },
        )
    }

    @Test
    fun `a value invented by the sdk is marked on a log's stamp as well as inside the change log, and one the app gave is not`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession {
                    test.onStateChange(TestStateValue.SystemValue("placeholder"), clock.now())
                    embrace.logInfo("with a placeholder")
                    test.onStateChange(TestStateValue.NonSystemValue("placeholder"), clock.now())
                }
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLastLog()
                assertTrue(log.generatedIn("test"))
                assertFalse(log.generatedIn("network"))

                val changes = getSingleSessionEnvelope().findChangeLog().changesOf("test")
                assertEquals(
                    listOf("system", null),
                    changes.map { it.attribute(StateAttributes.NEW_VALUE_TYPE) },
                )
            },
        )
    }

    @Test
    fun `a change is timed as its reporter said yet ordered by when it was recorded`() {
        var reportedAtMs = 0L
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession {
                    clock.tick(100)
                    test.onStateChange("first", clock.now())
                    clock.tick(100)
                    // a time before the change that was recorded ahead of it
                    reportedAtMs = clock.now() - 150
                    test.onStateChange("learned-late", reportedAtMs)
                    // neither of these times can be right, so neither report is a change
                    test.onStateChange("after-now", clock.now() + 60_000)
                    test.onStateChange("before-the-process", 1L)
                    embrace.logInfo("after the refused reports")
                }
            },
            assertAction = {
                val changes = getSingleSessionEnvelope().findChangeLog().changesOf("test")
                assertEquals(listOf("first", "learned-late"), changes.map { it.attribute(StateAttributes.NEW_VALUE) })
                assertEquals(reportedAtMs * 1_000_000, changes[1].timestampNanos)
                assertTrue(checkNotNull(changes[0].timestampNanos) > checkNotNull(changes[1].timestampNanos))
                assertTrue(changes[1].sequence() > changes[0].sequence())
                assertEquals("learned-late", getSingleLogEnvelope().getLastLog().packedValues()["test"])
            },
        )
    }

    @Test
    fun `past a state's limit the part says what it lacks, and a log still has the true value`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession {
                    repeat(CHANGES_PAST_LIMIT) { index -> test.onStateChange("value-$index", clock.now()) }
                    // the instrumentation says it missed three changes of its own before this one
                    test.onStateChange("last", clock.now(), droppedTransitions = 3)
                    embrace.logInfo("past the limit")
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().findChangeLog()
                val listed = changeLog.changesOf("test")
                assertEquals(STATE_LIMIT, listed.size)
                assertEquals(STATE_LIMIT.toString(), changeLog.attribute(StateAttributes.CHANGE_LIMIT_PREFIX + "test"))
                val refused = CHANGES_PAST_LIMIT + 1 - STATE_LIMIT
                assertEquals(refused.toString(), changeLog.attribute(StateAttributes.DROPPED_CHANGES))
                assertEquals((refused + 3).toString(), changeLog.attribute(StateAttributes.DROPPED_COUNT_PREFIX + "test"))
                assertEquals("last", changeLog.attribute(StateAttributes.FINAL_VALUE_PREFIX + "test"))
                val finalNumber = checkNotNull(changeLog.attribute(StateAttributes.FINAL_SEQUENCE_PREFIX + "test")).toLong()
                assertEquals(listed.last().sequence() + refused, finalNumber)
                assertNull(changeLog.attribute(StateAttributes.TRUNCATED))
                assertNull(changeLog.attribute(StateAttributes.GLOBAL_CHANGE_LIMIT))

                val log = getSingleLogEnvelope().getLastLog()
                assertEquals("last", log.packedValues()["test"])
                assertEquals(finalNumber.toString(), log.attribute(StateAttributes.SEQUENCE))
            },
        )
    }

    @Test
    fun `the limit across states is reached by a state whose own limit is above it, and the part says so`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                val wide = addDataSource { args ->
                    ConfigurableStateDataSource(args, name = "wide", defaultValue = "start", maxTransitions = 20_000)
                }
                recordSession {
                    repeat(GLOBAL_LIMIT + 50) { index -> wide.onStateChange("value-$index", clock.now()) }
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().findChangeLog()
                assertEquals(GLOBAL_LIMIT, changeLog.events?.size)
                assertEquals(GLOBAL_LIMIT.toString(), changeLog.attribute(StateAttributes.GLOBAL_CHANGE_LIMIT))
                assertNull(changeLog.attribute(StateAttributes.CHANGE_LIMIT_PREFIX + "wide"))
                assertTrue(checkNotNull(changeLog.attribute(StateAttributes.DROPPED_CHANGES)).toInt() >= 50)
                assertEquals("value-${GLOBAL_LIMIT + 49}", changeLog.attribute(StateAttributes.FINAL_VALUE_PREFIX + "wide"))
            },
        )
    }

    @Test
    fun `a change made outside any session part adds to its state's count and is listed in no part`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig().copy(backgroundActivityConfig = BackgroundActivityRemoteConfig(0f)),
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession { test.onStateChange("in-first-part", clock.now()) }
                test.onStateChange("between-parts", clock.now())
                recordSession()
                // nothing follows the last part to carry this
                test.onStateChange("after-the-last-part", clock.now())
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2).map { it.findChangeLog() }
                assertEquals(listOf("in-first-part"), first.changesOf("test").map { it.attribute(StateAttributes.NEW_VALUE) })
                assertTrue(second.changesOf("test").isEmpty())
                assertEquals("1", second.attribute(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX + "test"))
                assertEquals("between-parts", second.attribute(StateAttributes.INITIAL_VALUE_PREFIX + "test"))

                // the two parts' numbers meet: what the second opens at, less what changed between them
                val betweenParts = second.attributes.orEmpty()
                    .filter { it.key.orEmpty().startsWith(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX) }
                    .sumOf { checkNotNull(it.data).toLong() }
                val lastOfFirst = first.events.orEmpty().maxOf { it.sequence() }
                val opensAt = checkNotNull(second.attribute(StateAttributes.INITIAL_SEQUENCE)).toLong()
                assertEquals(lastOfFirst, opensAt - betweenParts)

                // with no later part to report it, this change is neither counted nor listed anywhere
                listOf(first, second).forEach { changeLog ->
                    assertTrue(changeLog.events.orEmpty().none { it.attribute(StateAttributes.NEW_VALUE) == "after-the-last-part" })
                    assertTrue(changeLog.attributes.orEmpty().none { it.data == "after-the-last-part" })
                }
            },
        )
    }

    @Test
    fun `every state has a value in the first stamp, and a part's opening values say what each was`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                recordSession { embrace.logInfo("first log") }
            },
            assertAction = {
                val stamp = getSingleLogEnvelope().getLastLog().packedValues()
                assertEquals("UNKNOWN", stamp["test"])
                assertTrue(stamp.keys.containsAll(listOf("test", "network", "power", "screen-automatic")))
                // power saving is reported whichever mode was read, not only when it is on
                assertEquals("normal", stamp["power"])

                // every state the stamp has is one the part opened with, or changed to in the part
                val changeLog = getSingleSessionEnvelope().findChangeLog()
                stamp.keys.forEach { name ->
                    val opened = changeLog.attribute(StateAttributes.INITIAL_VALUE_PREFIX + name) != null
                    assertTrue(name, opened || changeLog.changesOf(name).isNotEmpty())
                }
            },
        )
    }

    @Test
    fun `a change's attributes are limited to the keys its state declared, and none can stand in for its value`() {
        val declared = (1..9).map { "detail.$it" } + listOf("emb.app.state.new_value", "emb.state.forged")
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                val detailed = addDataSource { args ->
                    ConfigurableStateDataSource(
                        args = args,
                        name = "detailed",
                        defaultValue = "start",
                        maxTransitions = 100,
                        changeAttributeKeys = declared,
                        attributesOfValueLeft = { left -> (declared + "undeclared").associateWith { "of-$left" } },
                    )
                }
                recordSession { detailed.onStateChange("next", clock.now()) }
            },
            assertAction = {
                val change = getSingleSessionEnvelope().findChangeLog().changesOf("detailed").single()
                val own = change.attributes.orEmpty().filter { it.data == "of-start" }.map { it.key }
                assertEquals((1..7).map { "detail.$it" }, own)
                assertEquals("next", change.attribute(StateAttributes.NEW_VALUE))
                assertNull(change.attribute("emb.state.forged"))
                assertNull(change.attribute("undeclared"))
            },
        )
    }

    @Test
    fun `two changes a millisecond apart are told apart by their numbers, and what is made between has the first`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                val other = addDataSource { args ->
                    ConfigurableStateDataSource(args, name = "other", defaultValue = "start", maxTransitions = 100)
                }
                recordSession {
                    test.onStateChange("changed", clock.now())
                    embrace.logInfo("between the two")
                    val span = checkNotNull(embrace.startSpan("between"))
                    clock.tick(1)
                    other.onStateChange("changed", clock.now())
                    span.stop()
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.findChangeLog()
                val first = changeLog.changesOf("test").single().sequence()
                val second = changeLog.changesOf("other").single().sequence()
                assertEquals(first + 1, second)
                assertEquals(first.toString(), getSingleLogEnvelope().getLastLog().attribute(StateAttributes.SEQUENCE))
                assertEquals(first.toString(), part.findSpansByName("between").single().attribute(StateAttributes.SEQUENCE))
            },
        )
    }

    @Test
    fun `changes and logs from several threads at once each get a number, and each stamp is consistent with the change log`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                val states = (1..REPORTING_THREADS).map { index ->
                    addDataSource { args ->
                        ConfigurableStateDataSource(args, name = "state-$index", defaultValue = "start", maxTransitions = 1_000)
                    }
                }
                recordSession {
                    val start = CountDownLatch(1)
                    val reporters = states.mapIndexed { index, state ->
                        thread {
                            start.await()
                            repeat(CHANGES_PER_THREAD) { change -> state.onStateChange("$index-$change", clock.now()) }
                        }
                    }
                    val logger = thread {
                        start.await()
                        repeat(CONCURRENT_LOGS) { embrace.logInfo("log-$it") }
                    }
                    start.countDown()
                    (reporters + logger).forEach { it.join(10_000) }
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().findChangeLog()
                val numbers = changeLog.events.orEmpty().map { it.sequence() }
                assertEquals(numbers.sorted(), numbers)
                assertEquals(numbers.size, numbers.toSet().size)
                (1..REPORTING_THREADS).forEach { index ->
                    assertEquals(CHANGES_PER_THREAD, changeLog.changesOf("state-$index").size)
                }

                // each stamp matches the values replayed from the change log up to its own number, for every state
                val logs = getLogEnvelopes(1).flatMap { it.data.logs.orEmpty() }.filter { it.body.orEmpty().startsWith("log-") }
                assertEquals(CONCURRENT_LOGS, logs.size)
                logs.forEach { log ->
                    val number = checkNotNull(log.attribute(StateAttributes.SEQUENCE)).toLong()
                    assertEquals(changeLog.valuesAt(number), log.packedValues())
                }
            },
        )
    }

    @Test
    fun `a hosted sdk's report goes into the state that takes it, at the time it gives, and the latest report stands`() {
        var reportedAtMs = 0L
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                val picky = addDataSource { args ->
                    ConfigurableStateDataSource(
                        args = args,
                        name = "picky",
                        defaultValue = "start",
                        maxTransitions = 100,
                        hostedRule = { text -> text.takeUnless { it == "not-a-value" } },
                    )
                }
                val hosted = EmbraceInternalApi.internalInterface
                recordSession {
                    clock.tick(100)
                    reportedAtMs = clock.now() - 40
                    hosted.reportState("picky", "from-the-bridge", reportedAtMs)
                    embrace.logInfo("after the hosted report")

                    // none of these is a change
                    hosted.reportState("no-such-state", "value", clock.now())
                    hosted.reportState("test", "value", clock.now())
                    hosted.reportState("picky", "", clock.now())
                    hosted.reportState("picky", null, clock.now())
                    hosted.reportState("picky", "not-a-value", clock.now())
                    hosted.reportState(null, "value", clock.now())
                    assertEquals("UNKNOWN", test.getCurrentStateValue())

                    // the layer that reports last decides the value
                    picky.onStateChange("from-the-native-side", clock.now())
                    hosted.reportState("picky", "from-the-bridge-again", clock.now())
                }
            },
            assertAction = {
                val changes = getSingleSessionEnvelope().findChangeLog().changesOf("picky")
                assertEquals(
                    listOf("from-the-bridge", "from-the-native-side", "from-the-bridge-again"),
                    changes.map { it.attribute(StateAttributes.NEW_VALUE) },
                )
                assertEquals(reportedAtMs * 1_000_000, changes.first().timestampNanos)
                assertTrue(changes.none { it.attribute(StateAttributes.NEW_VALUE_TYPE) != null })
                assertEquals("from-the-bridge", getSingleLogEnvelope().getLastLog().packedValues()["picky"])
            },
        )
    }

    @Test
    fun `a payload says that the part was recorded while the rollout was part way`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig().copy(pctStateJournalEnabled = 99.99f),
            testCaseAction = { recordSession() },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertEquals(1, part.findSpansByName(StateAttributes.CHANGE_LOG_SPAN_NAME).size)
                val rollouts = checkNotNull(part.resource?.extras?.get(EnvelopeResourceSourceImpl.KEY_PCT_ROLLOUTS))
                assertTrue(rollouts, rollouts.split(',').contains("ast"))
            },
        )
    }

    @Test
    fun `the change log's ids derive from nothing but the part's id`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = { recordSession() },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val partId = checkNotNull(part.findSessionPartSpan().attribute(EmbSessionAttributes.EMB_SESSION_PART_ID))
                val digest = MessageDigest.getInstance("SHA-256").digest("states:$partId".toByteArray(Charsets.UTF_8))
                val hex = digest.joinToString("") { "%02x".format(it) }
                with(part.findChangeLog()) {
                    assertEquals(hex.substring(0, 32), traceId)
                    assertEquals(hex.substring(32, 48), spanId)
                    assertEquals("0000000000000000", parentSpanId)
                    assertNull(links)
                    assertEquals("true", attribute("emb.private"))
                    assertEquals("state", attribute("emb.type"))
                    assertEquals(partId, attribute(EmbSessionAttributes.EMB_SESSION_PART_ID))
                    val partSpan = part.findSessionPartSpan()
                    assertEquals(partSpan.startTimeNanos, startTimeNanos)
                    assertEquals(partSpan.endTimeNanos, endTimeNanos)
                    assertEquals(
                        partSpan.attribute(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER),
                        attribute(EmbSessionAttributes.EMB_PROCESS_IDENTIFIER),
                    )
                }
                // there is no per-state span, and no other span is of the type
                assertEquals(listOf(StateAttributes.CHANGE_LOG_SPAN_NAME), part.findSpansOfType(EmbType.State).map(Span::name))
            },
        )
    }

    @Test
    fun `the earlier telemetry about low power and network status still goes out next to the states`() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                recordSession {
                    simulateConnectivityChange(ConnectivityStatus.Wifi(false))
                    clock.tick(5)
                    simulateConnectivityChange(ConnectivityStatus.Wifi(true))
                    val powerManager = Shadows.shadowOf(application.getSystemService(Context.POWER_SERVICE) as PowerManager)
                    listOf(true, false).forEach { lowPower ->
                        powerManager.setIsPowerSaveMode(lowPower)
                        application.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                        clock.tick(5)
                    }
                }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                val changeLog = part.findChangeLog()
                // one condition, sent twice: as a state, and by the source that was there before states
                assertTrue(changeLog.changesOf("network").isNotEmpty())
                assertTrue(part.findSpansOfType(EmbType.System.NetworkStatus).isNotEmpty())
                assertTrue(changeLog.changesOf("power").isNotEmpty())
                assertTrue(part.findSpansOfType(EmbType.System.LowPower).isNotEmpty())
            },
        )
    }

    @Test
    fun `a screen name with an id inside it is recorded unaltered`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                recordSession {
                    EmbraceInternalApi.internalInterface.reportState("screen-automatic", "product/8843021", clock.now())
                }
            },
            assertAction = {
                val values = getSingleSessionEnvelope().findChangeLog().changesOf("screen-automatic")
                    .map { it.attribute(StateAttributes.NEW_VALUE) }
                assertTrue(values.toString(), values.contains("product/8843021"))
            },
        )
    }

    @Test
    fun `nothing is journaled where state capture itself is switched off`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig().copy(pctStateCaptureEnabledV2 = 0f),
            testCaseAction = {
                recordSession { embrace.logInfo("no state at all") }
            },
            assertAction = {
                val part = getSingleSessionEnvelope()
                assertTrue(part.findSpansOfType(EmbType.State).isEmpty())
                val keys = getSingleLogEnvelope().getLastLog().attributes.orEmpty().mapNotNull { it.key }
                assertTrue(keys.none { it.startsWith(StateAttributes.STEM) || it.startsWith("emb.state.") })
            },
        )
    }

    @Test
    fun `each of the sdk's own states is listed up to the limit it declared and only counted beyond it`() {
        val application = ApplicationProvider.getApplicationContext<Application>()
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                val hosted = EmbraceInternalApi.internalInterface
                val powerManager = Shadows.shadowOf(application.getSystemService(Context.POWER_SERVICE) as PowerManager)
                recordSession {
                    repeat(SCREEN_LIMIT + PAST_OWN_LIMIT) { index ->
                        hosted.reportState("screen-automatic", "screen-$index", clock.now())
                    }
                    repeat(STATE_LIMIT + PAST_OWN_LIMIT) { index ->
                        simulateConnectivityChange(ConnectivityStatus.Wifi(index % 2 == 0))
                        powerManager.setIsPowerSaveMode(index % 2 == 0)
                        application.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
                        Shadows.shadowOf(Looper.getMainLooper()).idle()
                    }
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().findChangeLog()
                mapOf("screen-automatic" to SCREEN_LIMIT, "network" to STATE_LIMIT, "power" to STATE_LIMIT).forEach { (name, limit) ->
                    assertEquals(name, limit, changeLog.changesOf(name).size)
                    assertEquals(name, limit.toString(), changeLog.attribute(StateAttributes.CHANGE_LIMIT_PREFIX + name))
                    // at least those made past the limit above, less one that may repeat the value the state already had
                    val leftOut = checkNotNull(changeLog.attribute(StateAttributes.DROPPED_COUNT_PREFIX + name)).toInt()
                    assertTrue("$name: $leftOut", leftOut >= PAST_OWN_LIMIT - 1)
                }
            },
        )
    }

    @Test
    fun `the stamp and the list of changes both flag the screen's starting value as the sdk's own, unlike the network's`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                // no activity has started yet, so the screen still has the value the sdk gave it
                embrace.logInfo("before any screen")
                recordSession()
            },
            assertAction = {
                val log = getSingleLogEnvelope().getLastLog()
                assertEquals("Initializing", log.packedValues()["screen-automatic"])
                assertTrue(log.generatedIn("screen-automatic"))
                assertFalse(log.generatedIn("network"))
                assertFalse(log.generatedIn("power"))

                // the background part the process began with lists each state's first value
                val firstPart = getSessionEnvelopes(1, ProcessState.BACKGROUND).single().findChangeLog()
                val screenStart = firstPart.changesOf("screen-automatic").first()
                assertEquals("Initializing", screenStart.attribute(StateAttributes.NEW_VALUE))
                assertEquals("system", screenStart.attribute(StateAttributes.NEW_VALUE_TYPE))
                assertNull(firstPart.changesOf("network").first().attribute(StateAttributes.NEW_VALUE_TYPE))
            },
        )
    }

    @Test
    fun `a log made between two parts is stamped with the value of its moment, which the next part can only count`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig().copy(backgroundActivityConfig = BackgroundActivityRemoteConfig(0f)),
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession { test.onStateChange("in-first-part", clock.now()) }
                test.onStateChange("between-once", clock.now())
                embrace.logInfo("between the parts")
                test.onStateChange("between-twice", clock.now())
                recordSession()
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2).map { it.findChangeLog() }
                val log = getSingleLogEnvelope().getLastLog()
                assertEquals("between-once", log.packedValues()["test"])

                // its number is past everything the first part lists and short of where the second opens
                val number = checkNotNull(log.attribute(StateAttributes.SEQUENCE)).toLong()
                val opensAt = checkNotNull(second.attribute(StateAttributes.INITIAL_SEQUENCE)).toLong()
                assertTrue(number > first.events.orEmpty().maxOf { it.sequence() })
                assertTrue(number < opensAt)

                // neither part lists that value: the second says only that the state changed twice unlisted
                listOf(first, second).forEach { changeLog ->
                    assertTrue(changeLog.events.orEmpty().none { it.attribute(StateAttributes.NEW_VALUE) == "between-once" })
                }
                assertEquals("2", second.attribute(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX + "test"))
                assertEquals("between-twice", second.attribute(StateAttributes.INITIAL_VALUE_PREFIX + "test"))
            },
        )
    }

    @Test
    fun `the first part a process records counts what changed before it began and opens at that total`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig().copy(backgroundActivityConfig = BackgroundActivityRemoteConfig(0f)),
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                // the state was given its starting value as the sdk started, and changes once more with no part open
                test.onStateChange("before-the-first-part", clock.now())
                recordSession()
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().findChangeLog()
                assertEquals("2", changeLog.attribute(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX + "test"))
                assertEquals("before-the-first-part", changeLog.attribute(StateAttributes.INITIAL_VALUE_PREFIX + "test"))
                assertTrue(changeLog.events.orEmpty().none { it.attribute(StateAttributes.NEW_VALUE) == "before-the-first-part" })
                assertEquals(changeLog.unlistedBefore(), checkNotNull(changeLog.attribute(StateAttributes.INITIAL_SEQUENCE)).toLong())
            },
        )
    }

    @Test
    fun `a part's opening number follows on from the part before it, also where that part left changes out`() {
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig().copy(backgroundActivityConfig = BackgroundActivityRemoteConfig(0f)),
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession {
                    repeat(CHANGES_PAST_LIMIT) { index -> test.onStateChange("value-$index", clock.now()) }
                }
                test.onStateChange("between-parts", clock.now())
                recordSession()
            },
            assertAction = {
                val (first, second) = getSessionEnvelopes(2).map { it.findChangeLog() }
                val leftOut = checkNotNull(first.attribute(StateAttributes.DROPPED_CHANGES)).toLong()
                assertEquals((CHANGES_PAST_LIMIT - STATE_LIMIT).toLong(), leftOut)

                // every change made in the first part took a number, whether it is listed or was left out
                val firstOpensAt = checkNotNull(first.attribute(StateAttributes.INITIAL_SEQUENCE)).toLong()
                val firstEndsAt = firstOpensAt + first.events.orEmpty().size + leftOut
                val secondOpensAt = checkNotNull(second.attribute(StateAttributes.INITIAL_SEQUENCE)).toLong()
                assertEquals(firstEndsAt, secondOpensAt - second.unlistedBefore())
            },
        )
    }

    @Test
    fun `a part that turned spans away for want of room still carries its change log`() {
        var turnedAway = 0
        testRule.runTest(
            persistedRemoteConfig = journaledRemoteConfig(),
            testCaseAction = {
                val test = findDataSource<TestStateDataSource>()
                recordSession {
                    test.onStateChange("first", clock.now())
                    repeat(SPANS_PAST_ROOM) { index ->
                        val span = embrace.startSpan("span-$index")
                        if (span.isRecording) span.stop() else turnedAway++
                    }
                }
            },
            assertAction = {
                assertTrue(turnedAway > 0)
                val part = getSingleSessionEnvelope()
                assertEquals(SPANS_PAST_ROOM - turnedAway, part.data.spans.orEmpty().count { it.name.orEmpty().startsWith("span-") })
                assertEquals(listOf("first"), part.findChangeLog().changesOf("test").map { it.attribute(StateAttributes.NEW_VALUE) })
            },
        )
    }

    /**
     * Sums the between-parts counters found on a change log, across all states.
     */
    private fun Span.unlistedBefore(): Long = attributes.orEmpty()
        .filter { it.key.orEmpty().startsWith(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX) }
        .sumOf { checkNotNull(it.data).toLong() }

    /**
     * Every state's value at [number], from what the part opened with and the changes it lists up to that number.
     */
    private fun Span.valuesAt(number: Long): Map<String, String> {
        val values = LinkedHashMap<String, String>()
        attributes.orEmpty().forEach { attribute ->
            val key = attribute.key.orEmpty()
            if (key.startsWith(StateAttributes.INITIAL_VALUE_PREFIX)) {
                values[key.removePrefix(StateAttributes.INITIAL_VALUE_PREFIX)] = checkNotNull(attribute.data)
            }
        }
        events.orEmpty().filter { it.sequence() <= number }.forEach { event ->
            val name = checkNotNull(event.name).removePrefix(StateAttributes.CHANGE_EVENT_NAME_PREFIX)
            values[name] = checkNotNull(event.attribute(StateAttributes.NEW_VALUE))
        }
        return values
    }

    private companion object {
        // run inline, so that what is written and emitted is there by the time a test looks
        const val STATE_LIMIT = 100
        const val CHANGES_PAST_LIMIT = 104
        const val GLOBAL_LIMIT = 10_000
        const val SCREEN_LIMIT = 1_000
        const val PAST_OWN_LIMIT = 5
        const val SPANS_PAST_ROOM = 520
        const val REPORTING_THREADS = 4
        const val CHANGES_PER_THREAD = 50
        const val CONCURRENT_LOGS = 40

        val inlineWorkers = listOf(
            Worker.Background.SessionPersistenceWorker,
            Worker.Background.StateReplayWorker,
            Worker.Background.NonIoRegWorker,
            Worker.Background.IoRegWorker,
        )
    }
}
