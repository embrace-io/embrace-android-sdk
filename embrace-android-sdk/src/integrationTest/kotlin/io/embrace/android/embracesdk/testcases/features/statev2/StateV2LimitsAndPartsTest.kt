package io.embrace.android.embracesdk.testcases.features.statev2

import io.embrace.android.embracesdk.assertions.getLastLog
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.StressStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateValue
import io.embrace.android.embracesdk.fakes.testSdkStorage
import io.embrace.android.embracesdk.internal.config.remote.BackgroundActivityRemoteConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.getSessionPartSpan
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDirectory
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.journal.JournalReadResult
import io.embrace.android.embracesdk.internal.state.journal.JournalReader
import io.embrace.android.embracesdk.internal.state.journal.JournalWriter
import io.embrace.android.embracesdk.internal.storage.SdkDir
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbracePayloadAssertionInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * How the change log and the journal behave at their limits and across the edges of session parts.
 */
@RunWith(RobolectricTestRunner::class)
internal class StateV2LimitsAndPartsTest {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) { stateV2Setup() }

    private fun noBackgroundConfig(): RemoteConfig =
        stateV2RemoteConfig().copy(backgroundActivityConfig = BackgroundActivityRemoteConfig(0f))

    private fun Span.number(key: String): Long? = attr(key)?.toLong()

    private fun Span.eventsOf(state: String) = stateEvents().filter { it.name == StateAttributes.CHANGE_LOG_EVENT_PREFIX + state }

    private fun Envelope<SessionPartPayload>.partSpan(): Span = checkNotNull(getSessionPartSpan())

    private fun partsDir(): File =
        testSdkStorage(testRule.services.appContext).dir(SdkDir.TELEMETRY_PENDING_SESSION_PARTS).toFile()

    private fun journalFiles(): Map<String, File> = (partsDir().list() ?: emptyArray())
        .filter { SessionPartDirectory.fromDirName(it) != null }
        .map { it to File(File(partsDir(), it), JournalWriter.FILE_NAME) }
        .filter { it.second.isFile }
        .toMap()

    private fun relaunchProcess() {
        testRule.services.networkConnectivityService.close()
        testRule.services.otelSdkConfig.close()
        testRule.services.workerThreadPool.close()
    }

    @Test
    fun `a state past its own limit lists only the limit and counts the rest as dropped`() {
        testRule.runTest(
            persistedRemoteConfig = noBackgroundConfig(),
            testCaseAction = {
                recordSession {
                    val source = findDataSource<TestStateDataSource>()
                    repeat(105) { source.onStateChange("v$it", clock.now()) }
                    findDataSource<StressStateDataSource>().onStateChange("after-limit", clock.now())
                    embrace.logInfo("after the limit")
                }
                clock.tick(20000)
                recordSession()
            },
            assertAction = {
                val parts = getSessionEnvelopes(2)
                val changeLog = parts.first().requireChangeLog()
                val events = changeLog.eventsOf("test")
                assertEquals(100, events.size)
                assertEquals((0 until 100).map { "v$it" }, events.map { it.attr(StateAttributes.NEW_VALUE) })
                assertEquals("100", changeLog.attr(StateAttributes.CHANGE_LIMIT_PREFIX + "test"))
                assertEquals("5", changeLog.attr(StateAttributes.DROPPED_COUNT_PREFIX + "test"))
                assertEquals("5", changeLog.attr(StateAttributes.DROPPED_CHANGES))
                assertEquals("v104", changeLog.attr(StateAttributes.FINAL_VALUE_PREFIX + "test"))

                val lastListedSeq = events.last().seq()
                assertEquals(lastListedSeq + 5, changeLog.number(StateAttributes.FINAL_SEQ_PREFIX + "test"))
                val stressNumber = changeLog.eventsOf("stress").single().seq()
                assertEquals(lastListedSeq + 6, stressNumber)

                val log = getSingleLogEnvelope().getLastLog()
                assertEquals("v104", unpack(checkNotNull(log.attr(StateAttributes.PACKED)))["test"])

                val counts = parts.map { it.partSpan().attr("emb.private.applied_limit.state_change_limit.drop") }
                assertEquals(listOf("5"), counts.filterNotNull())
            },
        )
    }

    @Test
    fun `changes past the limit across every state list the limit and count the rest as dropped`() {
        testRule.runTest(
            persistedRemoteConfig = noBackgroundConfig(),
            testCaseAction = {
                recordSession {
                    val source = findDataSource<StressStateDataSource>()
                    repeat(10_005) { source.onStateChange("s$it", clock.now()) }
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().requireChangeLog()
                assertEquals(10_000, changeLog.stateEvents().size)
                assertEquals("10000", changeLog.attr(StateAttributes.GLOBAL_CHANGE_LIMIT))
                // other states change too (the screen at foreground and background), so they share the 10,000
                val stressListed = changeLog.eventsOf("stress").size
                val dropped = changeLog.attributes.orEmpty()
                    .filter { it.key?.startsWith(StateAttributes.DROPPED_COUNT_PREFIX) == true }
                    .associate { checkNotNull(it.key).removePrefix(StateAttributes.DROPPED_COUNT_PREFIX) to checkNotNull(it.data).toInt() }
                assertEquals(10_005 - stressListed, dropped["stress"])
                assertEquals(dropped.values.sum().toString(), changeLog.attr(StateAttributes.DROPPED_CHANGES))
                assertEquals("s10004", changeLog.attr(StateAttributes.FINAL_VALUE_PREFIX + "stress"))
                assertNotNull(changeLog.attr(StateAttributes.FINAL_SEQ_PREFIX + "stress"))
                assertNull(changeLog.attr(StateAttributes.CHANGE_LIMIT_PREFIX + "stress"))
            },
        )
    }

    @Test
    fun `drops reported by instrumentation are counted and take no number`() {
        testRule.runTest(
            persistedRemoteConfig = noBackgroundConfig(),
            testCaseAction = {
                recordSession {
                    val source = findDataSource<TestStateDataSource>()
                    source.onStateChange("a", clock.now(), droppedTransitions = 3)
                    source.onStateChange("a", clock.now(), droppedTransitions = 3)
                    source.onStateChange("b", clock.now())
                    findDataSource<StressStateDataSource>().onStateChange("next", clock.now())
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().requireChangeLog()
                val events = changeLog.eventsOf("test")
                assertEquals(listOf("a", "b"), events.map { it.attr(StateAttributes.NEW_VALUE) })
                assertEquals("6", changeLog.attr(StateAttributes.DROPPED_COUNT_PREFIX + "test"))
                val numbers = listOf(events[0].seq(), events[1].seq(), changeLog.eventsOf("stress").single().seq())
                assertEquals(listOf(numbers[0], numbers[0] + 1, numbers[0] + 2), numbers)
                assertNull(changeLog.attr(StateAttributes.FINAL_VALUE_PREFIX + "test"))
                assertNull(changeLog.attr(StateAttributes.FINAL_SEQ_PREFIX + "test"))
            },
        )
    }

    @Test
    fun `transitions between parts are tallied by the following part only`() {
        testRule.runTest(
            persistedRemoteConfig = noBackgroundConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("inside", clock.now())
                }
                clock.tick(20000)
                val source = findDataSource<TestStateDataSource>()
                source.onStateChange("outside-1", clock.now())
                source.onStateChange("outside-2", clock.now())
                source.onStateChange("outside-3", clock.now())
                embrace.logInfo("between the parts")
                clock.tick(20000)
                recordSession()
            },
            assertAction = {
                val parts = getSessionEnvelopes(2)
                val first = parts[0].requireChangeLog()
                val second = parts[1].requireChangeLog()
                val listed = (first.stateEvents() + second.stateEvents()).mapNotNull { it.attr(StateAttributes.NEW_VALUE) }
                assertTrue(listed.none { it.startsWith("outside") })
                assertEquals("3", second.attr(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX + "test"))
                assertEquals("outside-3", second.attr(StateAttributes.INITIAL_VALUE_PREFIX + "test"))

                assertTrue(checkNotNull(second.number(StateAttributes.INITIAL_SEQ)) >= lastLogSeq())
                // the log made between the parts holds the true value, which no change log lists; the count names the state
                val between = getSingleLogEnvelope().data.logs.orEmpty().single { it.body == "between the parts" }
                assertEquals("outside-3", unpack(checkNotNull(between.attr(StateAttributes.PACKED)))["test"])

                val notInSession = second.attributes.orEmpty()
                    .filter { it.key?.startsWith(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX) == true }
                    .sumOf { checkNotNull(it.data).toLong() }
                val expected = checkNotNull(first.number(StateAttributes.INITIAL_SEQ)) +
                    first.stateEvents().size +
                    (first.number(StateAttributes.DROPPED_CHANGES) ?: 0L)
                assertEquals(expected, checkNotNull(second.number(StateAttributes.INITIAL_SEQ)) - notInSession)
            },
        )
    }

    private fun EmbracePayloadAssertionInterface.lastLogSeq(): Long =
        checkNotNull(getSingleLogEnvelope().getLastLog().attr(StateAttributes.SEQ)).toLong()

    @Test
    fun `the opening of a part lists all known states`() {
        testRule.runTest(
            persistedRemoteConfig = noBackgroundConfig(),
            testCaseAction = {
                recordSession()
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().requireChangeLog()
                listOf("network", "power", "screen-automatic", "test", "lazy-init", "stress").forEach { name ->
                    assertNotNull("no opening value for $name", changeLog.attr(StateAttributes.INITIAL_VALUE_PREFIX + name))
                }
                assertEquals("system", changeLog.attr(StateAttributes.INITIAL_VALUE_TYPE_PREFIX + "screen-automatic"))
            },
        )
    }

    @Test
    fun `a part that ends normally has a complete change log`() {
        testRule.runTest(
            persistedRemoteConfig = noBackgroundConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                }
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().requireChangeLog()
                assertNull(changeLog.attr(StateAttributes.TRUNCATED))
                assertEquals(Span.Status.UNSET, changeLog.status)
            },
        )
    }

    @Test
    fun `a part the process crashed in is delivered later with every change made before the crash`() {
        testRule.runTest(
            persistedRemoteConfig = noBackgroundConfig(),
            testCaseAction = {
                recordSession(endInBackground = false) {
                    val source = findDataSource<TestStateDataSource>()
                    source.onStateChange("before-1", clock.now())
                    clock.tick(10)
                    source.onStateChange("before-2", clock.now())
                    findDataSource<StressStateDataSource>().onStateChange("before-3", clock.now())
                    simulateJvmUncaughtException(RuntimeException("Boom!"))
                }
            },
            assertAction = {
                assertEquals(0, getSessionEnvelopes(0).size)
            },
        )
        relaunchProcess()
        testRule.runTest(
            persistedRemoteConfig = noBackgroundConfig(),
            testCaseAction = {},
            assertAction = {
                val changeLog = getSessionEnvelopes(1).single().requireChangeLog()
                assertEquals(listOf("before-1", "before-2"), changeLog.eventsOf("test").map { it.attr(StateAttributes.NEW_VALUE) })
                assertEquals(listOf("before-3"), changeLog.eventsOf("stress").map { it.attr(StateAttributes.NEW_VALUE) })
                assertNull(changeLog.attr(StateAttributes.TRUNCATED))
                assertEquals(Span.Status.UNSET, changeLog.status)
            },
        )
    }

    @Test
    fun `transitions after the final part leave no trace in the following launch`() {
        var startupCount: String? = null
        var firstPartId: String? = null
        testRule.runTest(
            persistedRemoteConfig = noBackgroundConfig(),
            testCaseAction = {
                recordSession()
                val source = findDataSource<TestStateDataSource>()
                source.onStateChange("lost-1", clock.now())
                source.onStateChange("lost-2", clock.now())
            },
            assertAction = {
                val changeLog = getSingleSessionEnvelope().requireChangeLog()
                startupCount = changeLog.attr(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX + "test")
                firstPartId = changeLog.attr(EmbSessionAttributes.EMB_SESSION_PART_ID)
            },
        )
        relaunchProcess()
        testRule.runTest(
            persistedRemoteConfig = noBackgroundConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("fresh", clock.now())
                }
            },
            assertAction = {
                // the earlier launch was stopped straight after delivering its part, so that part may be sent again
                val parts = runCatching { getSessionEnvelopes(2) }.getOrElse { getSessionEnvelopes(1) }
                    .filter { it.requireChangeLog().attr(EmbSessionAttributes.EMB_SESSION_PART_ID) != firstPartId }
                assertEquals(1, parts.size)
                parts.forEach { part ->
                    val changeLog = part.requireChangeLog()
                    // the count is what any launch has from its own startup, not the two changes left behind
                    assertEquals(startupCount, changeLog.attr(StateAttributes.NOT_IN_SESSION_COUNT_PREFIX + "test"))
                    val seen = changeLog.attributes.orEmpty().mapNotNull { it.data } +
                        changeLog.stateEvents().flatMap { event -> event.attributes.orEmpty().mapNotNull { it.data } }
                    assertTrue(seen.none { it.startsWith("lost") })
                    assertEquals(listOf("fresh"), changeLog.eventsOf("test").map { it.attr(StateAttributes.NEW_VALUE) })
                }
            },
        )
    }

    @Test
    fun `no span starts or stops per state at a change of part`() {
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig(),
            testCaseAction = {
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                }
                clock.tick(20000)
                recordSession {
                    findDataSource<TestStateDataSource>().onStateChange(TestStateValue.SystemValue("b"), clock.now())
                }
            },
            assertAction = {
                val parts = getSessionEnvelopes(2)
                parts.forEach { part ->
                    assertTrue(part.data.spans.orEmpty().none { it.name?.startsWith(StateAttributes.CHANGE_LOG_EVENT_PREFIX) == true })
                    assertNotNull(part.changeLog())
                }
            },
        )
    }

    @Test
    fun `a change of part leaves the new journal file to the worker`() {
        lateinit var before: Set<String>
        lateinit var afterChange: Set<String>
        lateinit var afterRun: Set<String>
        testRule.runTest(
            persistedRemoteConfig = stateV2RemoteConfig().copy(backgroundActivityConfig = BackgroundActivityRemoteConfig(100f)),
            setupAction = {
                getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker).blockingMode = true
            },
            testCaseAction = {
                val executor = testRule.setup.getFakedWorkerExecutor(Worker.Background.SessionPersistenceWorker)
                recordSession(endInBackground = true) {
                    findDataSource<TestStateDataSource>().onStateChange("a", clock.now())
                    executor.runCurrentlyBlocked()
                    before = journalFiles().keys
                }
                afterChange = journalFiles().keys
                executor.runCurrentlyBlocked()
                afterRun = journalFiles().keys
            },
        )
        assertTrue(before.isNotEmpty())
        assertEquals(before, afterChange)
        assertTrue("no new journal after the worker ran: $afterRun", (afterRun - before).isNotEmpty())
    }

    @Test
    fun `a journal file sits beside the part's metadata and grows by one record per change`() {
        testRule.runTest(
            persistedRemoteConfig = noBackgroundConfig(),
            testCaseAction = {
                recordSession {
                    val source = findDataSource<TestStateDataSource>()
                    val dirName = journalFiles().keys.maxWith(
                        compareBy<String> { checkNotNull(SessionPartDirectory.fromDirName(it)).timestamp },
                    )
                    val dir = File(partsDir(), dirName)
                    assertTrue(File(dir, "metadata.pb").isFile)
                    val file = File(dir, JournalWriter.FILE_NAME)
                    val reader = JournalReader(FakeErrorHandler())
                    var previous = file.readBytes()
                    var changes = changesIn(reader, previous)
                    repeat(5) { index ->
                        source.onStateChange("value-$index", clock.now())
                        val now = file.readBytes()
                        assertTrue(now.size > previous.size)
                        assertTrue(now.copyOf(previous.size).contentEquals(previous))
                        assertEquals(changes + 1, changesIn(reader, now))
                        changes += 1
                        previous = now
                    }
                }
            },
        )
    }

    private fun changesIn(reader: JournalReader, bytes: ByteArray): Int =
        (reader.read(bytes) as JournalReadResult.Read).journal.changes.size
}
