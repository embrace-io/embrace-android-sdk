package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.TestState
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.UNPARSEABLE_HOSTED_TEXT
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.state.StateChannels
import io.embrace.android.embracesdk.internal.state.StateCounts
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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

    private companion object {
        const val PROCESS_START_MS = 1_000L
        const val RACING_REPORTS = 2_000
        const val MAX_TRANSITIONS = 100
        const val CAPTURE_THREAD = "first-capture"
        const val PART_CHANGE_THREAD = "part-change"
        const val AWAIT_SECONDS = 5L
    }

    @Test
    fun `with the recorder on a data source emits a declaration, an initial value and then only changes`() {
        val declarations = mutableListOf<StateDeclaration>()
        val updates = mutableListOf<StateUpdate>()
        val recorded = recordedSource(declarations, updates)

        // reported before capture starts: the state does not exist yet
        recorded.onStateChange("too-early", args.clock.now())
        assertTrue(updates.isEmpty())
        assertEquals(1, limitCount(StateCounts.UNDECLARED_UPDATE))

        recorded.onDataCaptureEnabled()
        val declaration = declarations.single()
        assertEquals("test", declaration.name)
        assertEquals(100, declaration.changeLimit)
        assertEquals("UNKNOWN", updates.single().value.text)
        assertEquals(args.clock.now(), updates.single().timestampMs)

        // a part boundary means nothing to it, and it makes no span of its own
        recorded.onPreSessionEnd()
        recorded.onPostSessionChange()
        assertTrue(args.destination.createdStateTokens.isEmpty())
        assertTrue(recorded.currentStateAttributes().isEmpty())

        recorded.onStateChange("a", args.clock.now())
        recorded.onStateChange("a", args.clock.now())
        recorded.onStateChange("b", args.clock.now(), droppedTransitions = 2)
        recorded.onStateChange("b", args.clock.now(), droppedTransitions = 3)
        assertEquals(listOf("UNKNOWN", "a", "b", "b"), updates.map { it.value.text })
        assertEquals(listOf(0, 0, 2, 3), updates.map { it.droppedCount })
        assertTrue(updates.all { it.declaration === declaration })
    }

    @Test
    fun `outgoing value attributes ride on the next update unless it reports dropped changes`() {
        val updates = mutableListOf<StateUpdate>()
        val recorded = recordedSource(mutableListOf(), updates)
        recorded.onDataCaptureEnabled()

        recorded.onStateChange("a", args.clock.now())
        recorded.onStateChange("a", args.clock.now())
        recorded.onStateChange("b", args.clock.now(), transitionAttributes = mapOf("extra" to "1"))
        recorded.onStateChange("c", args.clock.now(), droppedTransitions = 1)
        recorded.onStateChange("d", args.clock.now())

        // outgoingValueAttributes ran once per change, including the one whose result was discarded, and not for the repeat
        assertEquals(listOf("UNKNOWN", "a", "b", "c"), recorded.left)
        assertEquals(
            listOf(emptyMap(), mapOf("left" to "UNKNOWN"), mapOf("left" to "a", "extra" to "1"), emptyMap(), mapOf("left" to "c")),
            updates.map { it.attributes },
        )
    }

    @Test
    fun `an update with an out-of-range timestamp is discarded but its dropped count is forwarded`() {
        val updates = mutableListOf<StateUpdate>()
        val recorded = recordedSource(mutableListOf(), updates)
        recorded.onDataCaptureEnabled()
        val now = args.clock.now()

        recorded.onStateChange("from-the-future", now + 1)
        recorded.onStateChange("from-before-the-process", PROCESS_START_MS - 1)
        recorded.onStateChange("UNKNOWN", now + 1)
        recorded.onStateChange("with-drops", now + 1, droppedTransitions = 4)
        assertEquals(4, limitCount(StateCounts.TIME_REFUSED))
        assertEquals(listOf("UNKNOWN", "UNKNOWN"), updates.map { it.value.text })
        assertEquals(4, updates.last().droppedCount)

        // at the edges the time is in range, and the value refused earlier is a change now
        recorded.onStateChange("from-the-future", now)
        recorded.onStateChange("at-process-start", PROCESS_START_MS)
        assertEquals(listOf("from-the-future", "at-process-start"), updates.takeLast(2).map { it.value.text })
        assertEquals(PROCESS_START_MS, updates.last().timestampMs)
    }

    @Test
    fun `trackAppliedLimit for a refused report runs with reportLock released`() {
        val updates = Collections.synchronizedList(mutableListOf<StateUpdate>())
        lateinit var recorded: LeavingStateDataSource
        var reportedWhileCounting = false
        val telemetry = object : InternalTelemetryService by FakeInternalTelemetryService() {
            override fun trackAppliedLimit(telemetryType: String, limitType: AppliedLimitType) {
                // a report from another thread would wait for the lock if this were called with it held
                val other = thread { recorded.onStateChange("from-another-thread", args.clock.now()) }
                other.join(TimeUnit.SECONDS.toMillis(5))
                reportedWhileCounting = !other.isAlive
            }
        }
        recorded = recordedSource(mutableListOf(), updates, telemetry)
        recorded.onDataCaptureEnabled()

        recorded.onStateChange("refused-for-its-time", args.clock.now() + 1)
        assertTrue(reportedWhileCounting)
        assertEquals("from-another-thread", updates.last().value.text)
    }

    @Test
    fun `hosted values pass through the same checks, and unparseable text is counted separately`() {
        val declarations = mutableListOf<StateDeclaration>()
        val updates = mutableListOf<StateUpdate>()
        val recorded = recordedSource(declarations, updates)
        recorded.onDataCaptureEnabled()
        val hosted = checkNotNull(declarations.single().hostedReports)

        hosted.onHostedReport("Cart", args.clock.now())
        hosted.onHostedReport("Cart", args.clock.now())
        hosted.onHostedReport(UNPARSEABLE_HOSTED_TEXT, args.clock.now() + 10)
        hosted.onHostedReport("Late", args.clock.now() + 10)
        recorded.onStateChange("Cart", args.clock.now())
        recorded.onStateChange("Home", args.clock.now())

        assertEquals(listOf("UNKNOWN", "Cart", "Home"), updates.map { it.value.text })
        assertEquals(mapOf("left" to "UNKNOWN"), updates[1].attributes)
        assertEquals(1, limitCount(StateCounts.HOSTED_VALUE))
        assertEquals(1, limitCount(StateCounts.TIME_REFUSED))
    }

    @Test
    fun `an empty string from onStateChange or the hosted handler emits no update and counts state_hosted_value`() {
        val declarations = mutableListOf<StateDeclaration>()
        val updates = mutableListOf<StateUpdate>()
        val recorded = recordedSource(declarations, updates)
        val now = args.clock.now()

        // onStateChange before onDataCaptureEnabled counts state_undeclared_update whatever the value
        recorded.onStateChange("", now)
        assertEquals(1, limitCount(StateCounts.UNDECLARED_UPDATE))
        assertEquals(0, limitCount(StateCounts.HOSTED_VALUE))

        recorded.onDataCaptureEnabled()
        recorded.onStateChange("", now)
        recorded.onStateChange("", now + 1)
        recorded.onStateChange("", now, droppedTransitions = 3)
        assertEquals(3, limitCount(StateCounts.HOSTED_VALUE))
        assertEquals(0, limitCount(StateCounts.TIME_REFUSED))
        assertEquals(listOf("UNKNOWN", "UNKNOWN"), updates.map { it.value.text })
        assertEquals(3, updates.last().droppedCount)

        // the data source is not asked what it makes of a hosted report with no text
        val hosted = checkNotNull(declarations.single().hostedReports)
        hosted.onHostedReport("", now)
        assertEquals(4, limitCount(StateCounts.HOSTED_VALUE))
        assertEquals(2, updates.size)

        // the value it had is still the one being left
        recorded.onStateChange("a", now)
        assertEquals(mapOf("left" to "UNKNOWN"), updates.last().attributes)
        assertEquals(1, limitCount(StateCounts.UNDECLARED_UPDATE))
    }

    @Test
    fun `an empty default value emits nothing until a non-empty report, which emits the declaration and then the first update`() {
        val declarations = mutableListOf<StateDeclaration>()
        val updates = mutableListOf<StateUpdate>()
        val recorded = recordedSource(declarations, updates, defaultValue = "")
        val emitted = mutableListOf<String>()
        args.eventBus.addHandler(StateChannels.DECLARATION) { emitted.add("declaration") }
        args.eventBus.addHandler(StateChannels.UPDATE) { emitted.add("update") }
        val now = args.clock.now()

        recorded.onDataCaptureEnabled()
        assertTrue(emitted.isEmpty())
        assertEquals(1, limitCount(StateCounts.HOSTED_VALUE))

        // refused reports emit nothing either, and their dropped counts wait
        recorded.onStateChange("", now, droppedTransitions = 1)
        recorded.onStateChange("too-late", now + 1, droppedTransitions = 2)
        assertTrue(emitted.isEmpty())
        assertEquals(2, limitCount(StateCounts.HOSTED_VALUE))
        assertEquals(1, limitCount(StateCounts.TIME_REFUSED))
        assertEquals(0, limitCount(StateCounts.UNDECLARED_UPDATE))

        // a count below zero that comes with the first value takes nothing off what was held back
        recorded.onStateChange("first", PROCESS_START_MS, transitionAttributes = mapOf("extra" to "1"), droppedTransitions = -1)
        assertEquals(listOf("declaration", "update"), emitted)
        with(updates.single()) {
            assertSame(declarations.single(), declaration)
            assertEquals("first", value.text)
            assertEquals(PROCESS_START_MS, timestampMs)
            assertEquals(3, droppedCount)
            assertTrue(attributes.isEmpty())
        }

        // from here on it behaves as a state declared at the start does
        recorded.onStateChange("second", now)
        checkNotNull(declarations.single().hostedReports).onHostedReport("", now)
        assertEquals(listOf("first", "second"), updates.map { it.value.text })
        assertEquals(mapOf("left" to "first"), updates.last().attributes)
        assertEquals(0, updates.last().droppedCount)
        assertEquals(3, limitCount(StateCounts.HOSTED_VALUE))
    }

    @Test
    fun `a second onDataCaptureEnabled call emits no declaration or update and makes no count`() {
        val declarations = mutableListOf<StateDeclaration>()
        val updates = mutableListOf<StateUpdate>()
        val recorded = recordedSource(declarations, updates)
        recorded.onDataCaptureEnabled()
        recorded.onStateChange("a", args.clock.now())

        recorded.onDataCaptureEnabled()
        assertEquals(1, declarations.size)
        assertEquals(listOf("UNKNOWN", "a"), updates.map { it.value.text })
        assertTrue((args.telemetryService as FakeInternalTelemetryService).appliedLimits.isEmpty())

        // nor does it for a data source whose default value is an empty string, which has emitted nothing yet
        val undeclared = recordedSource(declarations.apply { clear() }, updates.apply { clear() }, defaultValue = "")
        undeclared.onDataCaptureEnabled()
        undeclared.onDataCaptureEnabled()
        assertTrue(declarations.isEmpty())
        assertTrue(updates.isEmpty())
        assertEquals(1, limitCount(StateCounts.HOSTED_VALUE))
    }

    @Test
    fun `updates from two racing threads are emitted in the order they were compared, each leaving the one before it`() {
        val updates = mutableListOf<StateUpdate>()
        val recorded = recordedSource(mutableListOf(), updates)
        recorded.onDataCaptureEnabled()
        val start = CountDownLatch(1)
        val reporters = (0 until 2).map { reporter ->
            thread {
                start.await()
                repeat(RACING_REPORTS) { recorded.onStateChange("r$reporter-$it", args.clock.now()) }
            }
        }
        start.countDown()
        reporters.forEach { it.join() }

        // every update says which value it replaced, and that is always the value of the update emitted just before it
        assertEquals(2 * RACING_REPORTS + 1, updates.size)
        updates.zipWithNext().forEach { (before, after) ->
            assertEquals(before.value.text, after.attributes["left"])
        }
        assertEquals(updates.last().value.text, recorded.getCurrentStateValue().toString())
    }

    private fun recordedSource(
        declarations: MutableList<StateDeclaration>,
        updates: MutableList<StateUpdate>,
        telemetryService: InternalTelemetryService = FakeInternalTelemetryService(),
        defaultValue: Any = "UNKNOWN",
    ): LeavingStateDataSource {
        args = FakeInstrumentationArgs(
            configService = FakeConfigService(stateRecorderEnabled = true),
            processStartTimeMs = PROCESS_START_MS,
            telemetryService = telemetryService,
        )
        args.eventBus.addHandler(StateChannels.DECLARATION) { declarations.add(it) }
        args.eventBus.addHandler(StateChannels.UPDATE) { updates.add(it) }
        return LeavingStateDataSource(args, defaultValue)
    }

    private fun limitCount(name: String): Int =
        (args.telemetryService as FakeInternalTelemetryService).appliedLimits.count { it == name to AppliedLimitType.DROP }

    /**
     * A state whose changes carry the value being left, and which records each time that is collected.
     */
    private class LeavingStateDataSource(args: InstrumentationArgs, defaultValue: Any) : StateDataSource<Any>(
        args = args,
        stateTypeFactory = ::TestState,
        defaultValue = defaultValue,
        changeAttributeKeys = listOf("left", "extra"),
    ) {
        val left = mutableListOf<String>()

        override val acceptsHostedReports: Boolean = true

        override fun hostedValue(text: String): Any? = text.takeUnless { it == UNPARSEABLE_HOSTED_TEXT }

        override fun outgoingValueAttributes(value: Any): Map<String, String> {
            left.add(value.toString())
            return mapOf("left" to value.toString())
        }
    }
}
