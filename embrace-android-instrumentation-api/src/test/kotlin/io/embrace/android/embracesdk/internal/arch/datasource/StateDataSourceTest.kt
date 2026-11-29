package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.TestState
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.schema.SystemStateValue
import io.embrace.android.embracesdk.internal.config.resolved.AppStateConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class StateDataSourceTest {

    private lateinit var args: FakeInstrumentationArgs
    private lateinit var dataSource: TestStateDataSource
    private lateinit var journaledArgs: FakeInstrumentationArgs
    private lateinit var journaledClock: FakeClock
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var journaled: RecordingStateDataSource
    private lateinit var events: MutableList<Any>

    private val declarations: List<StateDeclaration> get() = events.filterIsInstance<StateDeclaration>()
    private val updates: List<StateUpdate> get() = events.filterIsInstance<StateUpdate>()

    @Before
    fun setUp() {
        args = FakeInstrumentationArgs(sessionPartIdSupplier = { "part-id" })
        dataSource = TestStateDataSource(args)

        journaledClock = FakeClock(NOW_MS)
        telemetryService = FakeInternalTelemetryService()
        journaledArgs = FakeInstrumentationArgs(
            configService = FakeConfigService(config = JOURNALED_CONFIG),
            clock = journaledClock,
            processStartTimeMs = PROCESS_START_MS,
            telemetryService = telemetryService,
            sessionPartIdSupplier = { "part-id" },
        )
        journaled = RecordingStateDataSource(journaledArgs)
        events = Collections.synchronizedList(mutableListOf())
        journaledArgs.eventBus.addHandler(StateDeclaration.KEY) { events.add(it) }
        journaledArgs.eventBus.addHandler(StateUpdate.KEY) { events.add(it) }
    }

    @Test
    fun `unrecorded transitions are only reported on the part where they happened`() {
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange("a", 1L)
        dataSource.onStateChange("a", 2L)
        dataSource.onPreSessionEnd()
        dataSource.onPostSessionChange()
        dataSource.onStateChange("b", 3L)
        dataSource.onPreSessionEnd()

        val (first, second) = args.destination.createdStateTokens
        assertEquals(UnrecordedTransitions(droppedByInstrumentation = 1), first.endUnrecordedTransitions)
        assertEquals(listOf(UnrecordedTransitions()), second.updateUnrecordedTransitions)
        assertEquals(UnrecordedTransitions(), second.endUnrecordedTransitions)
    }

    @Test
    fun `transitions over the limit are counted as dropped`() {
        dataSource.onDataCaptureEnabled()
        repeat(MAX_TRANSITIONS + 3) {
            dataSource.onStateChange("value-$it", it.toLong())
        }
        dataSource.onPreSessionEnd()

        val token = args.destination.createdStateTokens.single()
        assertEquals(MAX_TRANSITIONS, token.transitions.size)
        assertEquals(UnrecordedTransitions(droppedByInstrumentation = 3), token.endUnrecordedTransitions)
    }

    @Test
    fun `a state span still open when another is started is ended`() {
        dataSource.onDataCaptureEnabled()
        // a part change that starts its span before the previous part's span was taken
        dataSource.onPostSessionChange()

        val tokens = args.destination.createdStateTokens
        assertEquals(2, tokens.size)
        assertNotEquals(0L, tokens[0].endTimeMs)
        assertEquals(0L, tokens[1].endTimeMs)
    }

    /**
     * The first capture of an async source runs on a worker. A part change while it is starting its span waits for it, then
     * ends that span and starts the new part's, so the span left open is the new part's.
     */
    @Test
    fun `a part change during the first capture leaves the new part's span open`() {
        val starters = Collections.synchronizedList(mutableListOf<String>())
        val capturing = CountDownLatch(1)
        val release = CountDownLatch(1)
        // recorded after any hold, so the names line up with the tokens in the order they are created
        args.destination.onStartSessionPartStateCapture = {
            if (Thread.currentThread().name == CAPTURE_THREAD) {
                capturing.countDown()
                release.await(AWAIT_SECONDS, TimeUnit.SECONDS)
            }
            starters.add(Thread.currentThread().name)
        }

        val capture = thread(name = CAPTURE_THREAD) { dataSource.onDataCaptureEnabled() }
        capturing.await(AWAIT_SECONDS, TimeUnit.SECONDS)
        val partChange = thread(name = PART_CHANGE_THREAD) {
            dataSource.onPreSessionEnd()
            dataSource.onPostSessionChange()
        }
        val deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(AWAIT_SECONDS)
        while (partChange.isAlive && partChange.state != Thread.State.BLOCKED && System.currentTimeMillis() < deadline) {
            Thread.yield()
        }
        release.countDown()
        capture.join()
        partChange.join()

        val tokens = args.destination.createdStateTokens
        val openStarters = tokens.indices.filter { tokens[it].endTimeMs == 0L }.map { starters[it] }
        assertEquals(listOf(PART_CHANGE_THREAD), openStarters)
    }

    /**
     * A part change ends the part's span, builds the ending part's payload while that part is still the active one, then starts
     * the next part's span. A first capture in between leaves the span to the part change.
     */
    @Test
    fun `a first capture between a part's end and the next part's start leaves only the next part's span`() {
        dataSource.onPreSessionEnd()
        dataSource.onDataCaptureEnabled()
        dataSource.onPostSessionChange()

        val tokens = args.destination.createdStateTokens
        assertEquals(1, tokens.size)
        assertEquals(0L, tokens.single().endTimeMs)
    }

    @Test
    fun `journaled capture declares the state once and then gives it its default value`() {
        journaled.onDataCaptureEnabled()
        journaled.onDataCaptureEnabled()
        journaled.onStateChange("a", NOW_MS)

        assertTrue(events[0] is StateDeclaration)
        assertTrue(events[1] is StateUpdate)
        val declaration = declarations.single()
        assertEquals("test", declaration.name)
        assertEquals(JOURNALED_LIMIT, declaration.maxChangesInPart)
        assertEquals(KEYS, declaration.attributeKeys)

        val first = updates.first()
        assertEquals("test", first.name)
        assertEquals(StateValue("UNKNOWN"), first.value)
        assertEquals(NOW_MS, first.timeMs)
        assertEquals(emptyMap<String, String>(), first.attributes)
        assertEquals(0, first.droppedChanges)
        assertEquals(StateValue("a"), updates.last().value)
    }

    @Test
    fun `a journaled data source makes no span and does nothing at a session part boundary`() {
        journaled.onDataCaptureEnabled()
        journaled.onPreSessionEnd()
        journaled.onPostSessionChange()
        journaled.onStateChange("a", NOW_MS)
        journaled.onPreSessionEnd()
        journaled.onPostSessionChange()

        assertTrue(journaledArgs.destination.createdStateTokens.isEmpty())
        assertTrue(journaledArgs.destination.createdSpans.isEmpty())
        assertEquals(1, declarations.size)
        assertEquals(2, updates.size)
    }

    @Test
    fun `a report that repeats the value held emits nothing and a new value emits one update with the reported time`() {
        journaled.onDataCaptureEnabled()
        journaled.onStateChange("UNKNOWN", NOW_MS)
        assertEquals(1, updates.size)

        journaled.onStateChange("a", PROCESS_START_MS + 10)
        journaled.onStateChange("a", PROCESS_START_MS + 20)

        assertEquals(2, updates.size)
        with(updates.last()) {
            assertEquals(StateValue("a"), value)
            assertEquals(PROCESS_START_MS + 10, timeMs)
            assertEquals(0, droppedChanges)
        }
    }

    @Test
    fun `a value is cut to the length a value keeps before it is compared`() {
        journaled.onDataCaptureEnabled()
        val head = "x".repeat(MAX_VALUE_LENGTH)
        journaled.onStateChange(head + "first-tail", NOW_MS)
        journaled.onStateChange(head + "second-tail", NOW_MS)

        assertEquals(2, updates.size)
        assertEquals(MAX_VALUE_LENGTH, updates.last().value.text.length)
        assertTrue(updates.last().value.text.startsWith("x".repeat(CUT_PREFIX_LENGTH)))
    }

    @Test
    fun `a system value is emitted as generated and is not the same value as ordinary text`() {
        journaled.onDataCaptureEnabled()
        journaled.onStateChange(SystemText("shown"), NOW_MS)
        journaled.onStateChange("shown", NOW_MS)
        journaled.onStateChange("shown", NOW_MS)

        assertEquals(3, updates.size)
        assertEquals(StateValue("shown", generated = true), updates[1].value)
        assertTrue(updates[1].value.generated)
        assertEquals(StateValue("shown", generated = false), updates[2].value)
        assertFalse(updates[2].value.generated)
    }

    @Test
    fun `a report with a time the clock cannot have seen is counted and leaves the value held as it was`() {
        journaled.onDataCaptureEnabled()
        journaled.onStateChange("a", NOW_MS)

        journaled.onStateChange("b", PROCESS_START_MS - 1)
        journaled.onStateChange("b", NOW_MS + 1)
        journaled.onStateChange("a", PROCESS_START_MS - 1)

        assertEquals(2, updates.size)
        assertEquals(
            List(3) { "state_change_time" to AppliedLimitType.DROP },
            telemetryService.appliedLimits,
        )

        journaled.onStateChange("b", NOW_MS)
        assertEquals(3, updates.size)
        assertEquals(StateValue("b"), updates.last().value)
    }

    @Test
    fun `a time equal to the process start or to now is accepted`() {
        journaled.onDataCaptureEnabled()
        journaled.onStateChange("a", PROCESS_START_MS)
        journaled.onStateChange("b", NOW_MS)

        assertEquals(listOf(NOW_MS, PROCESS_START_MS, NOW_MS), updates.map { it.timeMs })
        assertTrue(telemetryService.appliedLimits.isEmpty())
    }

    @Test
    fun `what is known of the value being left is gathered only for a change and goes on the update with the reporter's attributes`() {
        journaled.leavingAttributes = mapOf("left" to "1", "shared" to "from-left")
        journaled.onDataCaptureEnabled()
        assertTrue(journaled.leftValues.isEmpty())

        journaled.onStateChange("a", NOW_MS, transitionAttributes = mapOf("reported" to "2", "shared" to "from-reporter"))
        journaled.onStateChange("a", NOW_MS)
        journaled.onStateChange(SystemText("b"), NOW_MS)

        assertEquals(listOf(StateValue("UNKNOWN"), StateValue("a")), journaled.leftValues)
        assertEquals(
            mapOf("left" to "1", "reported" to "2", "shared" to "from-reporter"),
            updates[1].attributes,
        )
        assertEquals(mapOf("left" to "1", "shared" to "from-left"), updates[2].attributes)
    }

    @Test
    fun `a report with dropped changes is emitted even when it repeats the value and carries no attributes`() {
        journaled.leavingAttributes = mapOf("left" to "1")
        journaled.onDataCaptureEnabled()
        journaled.onStateChange("a", NOW_MS)

        journaled.onStateChange("a", NOW_MS, transitionAttributes = mapOf("reported" to "2"), droppedTransitions = 3)

        assertEquals(3, updates.size)
        with(updates.last()) {
            assertEquals(StateValue("a"), value)
            assertEquals(3, droppedChanges)
            assertTrue(attributes.isEmpty())
        }
        assertEquals(listOf(StateValue("UNKNOWN")), journaled.leftValues)
    }

    @Test
    fun `a change with dropped changes collects the outgoing value's attributes without emitting them`() {
        journaled.leavingAttributes = mapOf("left" to "1")
        journaled.onDataCaptureEnabled()
        journaled.onStateChange("a", NOW_MS)

        journaled.onStateChange("b", NOW_MS, transitionAttributes = mapOf("reported" to "2"), droppedTransitions = 2)

        assertEquals(listOf(StateValue("UNKNOWN"), StateValue("a")), journaled.leftValues)
        with(updates.last()) {
            assertEquals(StateValue("b"), value)
            assertEquals(2, droppedChanges)
            assertTrue(attributes.isEmpty())
        }
        journaled.onStateChange("b", NOW_MS)
        assertEquals(3, updates.size)
    }

    @Test
    fun `a hosted report is judged as a native one is and its value is never generated`() {
        journaled.leavingAttributes = mapOf("left" to "1")
        journaled.onDataCaptureEnabled()

        journaled.onHostedReport("UNKNOWN", NOW_MS)
        assertEquals(1, updates.size)

        journaled.onHostedReport("a", PROCESS_START_MS + 5)
        journaled.onHostedReport("a", PROCESS_START_MS + 6)
        assertEquals(2, updates.size)
        with(updates.last()) {
            assertEquals(StateValue("a", generated = false), value)
            assertEquals(PROCESS_START_MS + 5, timeMs)
            assertEquals(mapOf("left" to "1"), attributes)
            assertEquals(0, droppedChanges)
        }
        assertEquals(listOf(StateValue("UNKNOWN")), journaled.leftValues)

        val head = "y".repeat(MAX_VALUE_LENGTH)
        journaled.onHostedReport(head + "1", NOW_MS)
        journaled.onHostedReport(head + "2", NOW_MS)
        assertEquals(3, updates.size)
        assertEquals(MAX_VALUE_LENGTH, updates.last().value.text.length)
        assertTrue(updates.last().value.text.startsWith("y".repeat(CUT_PREFIX_LENGTH)))

        journaled.onHostedReport("early", PROCESS_START_MS - 1)
        journaled.onHostedReport("late", NOW_MS + 1)
        assertEquals(3, updates.size)
        assertEquals(2, telemetryService.appliedLimits.size)
        assertEquals("state_change_time", telemetryService.appliedLimits.first().first)

        journaled.onStateChange(SystemText("same"), NOW_MS)
        journaled.onHostedReport("same", NOW_MS)
        assertEquals(5, updates.size)
        assertFalse(updates.last().value.generated)
    }

    @Test
    fun `the latest report stands whichever of a native and a hosted report made it`() {
        journaled.onDataCaptureEnabled()

        journaled.onHostedReport("x", NOW_MS)
        journaled.onStateChange("x", NOW_MS)
        assertEquals(2, updates.size)

        journaled.onStateChange("y", NOW_MS)
        journaled.onHostedReport("x", NOW_MS)
        journaled.onStateChange("x", NOW_MS)
        assertEquals(listOf("UNKNOWN", "x", "y", "x"), updates.map { it.value.text })
    }

    @Test
    fun `two threads reporting alternating values leave the last update as the value the data source holds`() {
        journaled.onDataCaptureEnabled()
        val start = CountDownLatch(1)
        val threads = listOf("a", "b").map { prefix ->
            thread {
                start.await(AWAIT_SECONDS, TimeUnit.SECONDS)
                repeat(REPORTS_PER_THREAD) { i ->
                    journaled.onStateChange("$prefix${i % 2}", NOW_MS)
                }
            }
        }
        start.countDown()
        threads.forEach(Thread::join)

        val last = updates.last()
        val emittedBefore = updates.size
        journaled.onStateChange(last.value.text, NOW_MS)
        assertEquals(emittedBefore, updates.size)
        assertEquals(last.value.text, journaled.getCurrentStateValue())
    }

    @Test
    fun `without journaling nothing is declared or emitted and the current state still shows in attributes`() {
        val plainArgs = FakeInstrumentationArgs(sessionPartIdSupplier = { "part-id" })
        val plainEvents = Collections.synchronizedList(mutableListOf<Any>())
        plainArgs.eventBus.addHandler(StateDeclaration.KEY) { plainEvents.add(it) }
        plainArgs.eventBus.addHandler(StateUpdate.KEY) { plainEvents.add(it) }
        val plain = TestStateDataSource(plainArgs)

        plain.onDataCaptureEnabled()
        plain.onStateChange("a", plainArgs.clock.now())
        plain.onHostedReport("b", plainArgs.clock.now())

        assertTrue(plainEvents.isEmpty())
        assertEquals("a", plain.currentStateAttributes()["emb.state.test"])
    }

    @Test
    fun `a journaled data source has no current state attributes`() {
        journaled.onDataCaptureEnabled()
        journaled.onStateChange("a", NOW_MS)

        assertTrue(journaled.currentStateAttributes().isEmpty())
    }

    private class SystemText(private val text: String) : SystemStateValue {
        override fun toString(): String = text
    }

    private class RecordingStateDataSource(args: InstrumentationArgs) : StateDataSource<Any>(
        args = args,
        stateTypeFactory = ::TestState,
        defaultValue = "UNKNOWN",
        maxTransitions = JOURNALED_LIMIT,
        changeAttributeKeys = KEYS,
    ) {
        val leftValues = Collections.synchronizedList(mutableListOf<StateValue>())
        var leavingAttributes: Map<String, String> = emptyMap()

        override fun attributesOfValueBeingLeft(value: StateValue): Map<String, String> {
            leftValues.add(value)
            return leavingAttributes
        }
    }

    private companion object {
        const val NOW_MS = 10_000L
        const val PROCESS_START_MS = 1_000L
        const val JOURNALED_LIMIT = 7
        const val MAX_VALUE_LENGTH = 2_000
        const val CUT_PREFIX_LENGTH = 1_990
        const val REPORTS_PER_THREAD = 5_000
        val KEYS = listOf("first.key", "second.key")
        val JOURNALED_CONFIG = EmbraceConfig(
            appState = { AppStateConfig(enabled = { true }) },
            persistence = { PersistenceConfig(multiFileEnabled = { true }) },
        )

        const val MAX_TRANSITIONS = 100
        const val CAPTURE_THREAD = "first-capture"
        const val PART_CHANGE_THREAD = "part-change"
        const val AWAIT_SECONDS = 5L
    }
}
