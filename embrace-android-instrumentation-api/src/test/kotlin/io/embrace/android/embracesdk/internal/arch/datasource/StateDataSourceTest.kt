package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.internal.arch.schema.SystemStateValue
import io.embrace.android.embracesdk.internal.state.StateCaptureSettings
import io.embrace.android.embracesdk.internal.state.StateChannels
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.utils.event.EventHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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

    @Before
    fun setUp() {
        args = FakeInstrumentationArgs(sessionPartIdSupplier = { "part-id" })
        dataSource = TestStateDataSource(args)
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

    // recorder mode

    private lateinit var events: MutableList<Any>
    private lateinit var counts: MutableList<StateCount>
    private lateinit var clock: FakeClock
    private lateinit var recorder: StateRecorder

    private fun startReportingToRecorder(declaredKeys: List<String> = emptyList()) {
        clock = FakeClock()
        events = Collections.synchronizedList(mutableListOf())
        counts = Collections.synchronizedList(mutableListOf())
        args = FakeInstrumentationArgs(
            clock = clock,
            stateCapture = StateCaptureSettings(
                enabled = true,
                processStartMs = clock.now() - PROCESS_AGE_MS,
                counter = { counts.add(it) },
            ),
        )
        recorder = StateRecorder(clock, args.stateCapture.counter)
        args.eventBus.addHandler(StateChannels.DECLARATIONS, recorder.declarationHandler)
        args.eventBus.addHandler(StateChannels.UPDATES, recorder.updateHandler)
        args.eventBus.addHandler(StateChannels.DECLARATIONS, EventHandler { events.add(it) })
        args.eventBus.addHandler(StateChannels.UPDATES, EventHandler { events.add(it) })
        dataSource = TestStateDataSource(args, declaredKeys)
    }

    private fun updates(): List<StateUpdate> = events.filterIsInstance<StateUpdate>()

    @Test
    fun `the declaration is emitted before the first update and the initial value is reported when capture starts`() {
        startReportingToRecorder()
        dataSource.onDataCaptureEnabled()

        val declaration = events[0] as StateDeclaration
        assertEquals("test", declaration.name)
        assertEquals(100, declaration.limit)
        val first = events[1] as StateUpdate
        assertSame(declaration, first.declaration)
        assertEquals("UNKNOWN", first.value.text)
        assertEquals(clock.now(), first.timeMs)
        assertEquals(2, events.size)
        assertEquals("UNKNOWN", recorder.current().valueOf("test")?.text)
        assertEquals(1L, recorder.current().seq)
    }

    @Test
    fun `a report before capture starts declares the state first`() {
        startReportingToRecorder()
        dataSource.onStateChange("a", clock.now())

        assertTrue(events[0] is StateDeclaration)
        assertEquals(listOf("UNKNOWN", "a"), updates().map { it.value.text })
        assertEquals(1, events.count { it is StateDeclaration })
    }

    @Test
    fun `a repeat of the current value is not emitted`() {
        startReportingToRecorder()
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange("a", clock.now())
        dataSource.onStateChange("a", clock.now())
        dataSource.onStateChange("UNKNOWN", clock.now())
        dataSource.onStateChange("UNKNOWN", clock.now())

        assertEquals(listOf("UNKNOWN", "a", "UNKNOWN"), updates().map { it.value.text })
        assertTrue(counts.isEmpty())
    }

    @Test
    fun `values that differ only after 2000 characters are equal`() {
        startReportingToRecorder()
        dataSource.onDataCaptureEnabled()
        val base = "x".repeat(StateValue.MAX_VALUE_LENGTH)
        dataSource.onStateChange(base + "one", clock.now())
        dataSource.onStateChange(base + "two", clock.now())

        assertEquals(2, updates().size)
        assertEquals(StateValue.MAX_VALUE_LENGTH, updates().last().value.text.length)
    }

    @Test
    fun `an update with dropped transitions is emitted even if the value repeats and carries no attributes`() {
        startReportingToRecorder(declaredKeys = listOf("key"))
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange("a", clock.now(), mapOf("key" to "v"))
        dataSource.onStateChange("a", clock.now(), mapOf("key" to "w"), droppedTransitions = 2)

        val last = updates().last()
        assertEquals(3, updates().size)
        assertEquals("a", last.value.text)
        assertEquals(2, last.droppedCount)
        assertTrue(last.attributes.isEmpty())
        assertEquals(2L, recorder.current().seq)
    }

    @Test
    fun `a change carries the attributes it was reported with`() {
        startReportingToRecorder(declaredKeys = listOf("key"))
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange("a", clock.now(), mapOf("key" to "v"))

        assertEquals(mapOf("key" to "v"), updates().last().attributes)
        assertEquals(0, updates().last().droppedCount)
    }

    @Test
    fun `an sdk-generated value is marked as such and the same text from the app is a different value`() {
        startReportingToRecorder()
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange(GeneratedValue("x"), clock.now())
        dataSource.onStateChange("x", clock.now())

        assertEquals(listOf(false, true, false), updates().map { it.value.system })
        assertEquals(listOf("UNKNOWN", "x", "x"), updates().map { it.value.text })
    }

    @Test
    fun `a report timed before process start is refused and changes nothing`() {
        startReportingToRecorder()
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange("a", clock.now())
        val before = events.size

        dataSource.onStateChange("b", args.stateCapture.processStartMs - 1)

        assertEquals(before, events.size)
        assertEquals("a", dataSource.getCurrentStateValue())
        assertEquals(listOf(StateCount.TIME_REFUSED), counts)
        assertEquals(2L, recorder.current().seq)
    }

    @Test
    fun `a report timed in the future is refused and the same value later in range is a change`() {
        startReportingToRecorder()
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange("a", clock.now())

        dataSource.onStateChange("b", clock.now() + FUTURE_MS)
        assertEquals("a", dataSource.getCurrentStateValue())
        assertEquals(listOf(StateCount.TIME_REFUSED), counts)
        assertEquals(2, updates().size)

        dataSource.onStateChange("b", clock.now())
        assertEquals("b", dataSource.getCurrentStateValue())
        assertEquals("b", updates().last().value.text)
        assertEquals(3L, recorder.current().seq)
        assertEquals(listOf(StateCount.TIME_REFUSED), counts)
    }

    @Test
    fun `a report at process start time is accepted`() {
        startReportingToRecorder()
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange("a", args.stateCapture.processStartMs)

        assertTrue(counts.isEmpty())
        assertEquals(args.stateCapture.processStartMs, updates().last().timeMs)
    }

    @Test
    fun `recorder mode starts no state span`() {
        startReportingToRecorder()
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange("a", clock.now())
        dataSource.onPreSessionEnd()
        dataSource.onPostSessionChange()

        assertTrue(args.destination.createdStateTokens.isEmpty())
        assertTrue(dataSource.currentStateAttributes().isEmpty())
    }

    @Test
    fun `a hosted report is judged like the data source's own and is never marked as generated`() {
        startReportingToRecorder()
        dataSource.onDataCaptureEnabled()
        val hosted = recorder.hostedReceiverFor("test")
        assertNotNull(hosted)

        hosted?.onHostedReport("hosted", clock.now())
        assertEquals("hosted", recorder.current().valueOf("test")?.text)
        assertFalse(recorder.current().valueOf("test")?.system == true)
        val afterFirst = recorder.current().seq

        // a repeat of the current value is not emitted, whoever reported it
        hosted?.onHostedReport("hosted", clock.now())
        dataSource.onStateChange("hosted", clock.now())
        assertEquals(afterFirst, recorder.current().seq)
        assertTrue(counts.isEmpty())

        // an out-of-range report is refused and counted
        hosted?.onHostedReport("late", args.stateCapture.processStartMs - 1)
        hosted?.onHostedReport("early", clock.now() + FUTURE_MS)
        assertEquals(listOf(StateCount.TIME_REFUSED, StateCount.TIME_REFUSED), counts)
        assertEquals(afterFirst, recorder.current().seq)
    }

    @Test
    fun `a hosted report matching a generated value's text is a change and not marked as generated`() {
        startReportingToRecorder()
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange(GeneratedValue("x"), clock.now())
        assertTrue(recorder.current().valueOf("test")?.system == true)

        recorder.hostedReceiverFor("test")?.onHostedReport("x", clock.now())

        assertEquals("x", recorder.current().valueOf("test")?.text)
        assertFalse(recorder.current().valueOf("test")?.system == true)
        assertEquals(3L, recorder.current().seq)
    }

    @Test
    fun `hosted and own reports are applied in one order across threads`() {
        startReportingToRecorder()
        dataSource.onDataCaptureEnabled()
        val hosted = recorder.hostedReceiverFor("test")
        val start = CountDownLatch(1)
        val threads = (0 until 4).map { t ->
            thread {
                start.await()
                repeat(200) { k ->
                    val text = "$t-$k"
                    if (t % 2 == 0) hosted?.onHostedReport(text, clock.now()) else dataSource.onStateChange(text, clock.now())
                }
            }
        }
        start.countDown()
        threads.forEach { it.join(TimeUnit.SECONDS.toMillis(AWAIT_SECONDS)) }

        // the last update emitted matches the recorder's value and every update was a real change
        assertEquals(updates().last().value.text, recorder.current().valueOf("test")?.text)
        assertEquals(updates().size.toLong(), recorder.current().seq)
        assertNull(counts.firstOrNull())
    }

    private class GeneratedValue(private val text: String) : SystemStateValue {
        override fun toString(): String = text
    }

    private companion object {
        const val MAX_TRANSITIONS = 100
        const val CAPTURE_THREAD = "first-capture"
        const val PART_CHANGE_THREAD = "part-change"
        const val AWAIT_SECONDS = 5L
        const val PROCESS_AGE_MS = 10_000L
        const val FUTURE_MS = 60_000L
    }
}
