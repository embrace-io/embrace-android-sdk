package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.State
import io.embrace.android.embracesdk.internal.arch.schema.SystemStateValue
import io.embrace.android.embracesdk.internal.state.StateCounts
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class JournaledStateDataSourceTest {

    private lateinit var args: FakeInstrumentationArgs
    private lateinit var dataSource: ScreenLikeDataSource
    private val declarations = Collections.synchronizedList(ArrayList<StateDeclaration>())
    private val updates = Collections.synchronizedList(ArrayList<StateUpdate>())
    private val busOrder = Collections.synchronizedList(ArrayList<String>())

    @Before
    fun setUp() {
        args = FakeInstrumentationArgs(
            configService = FakeConfigService(stateV2Enabled = true),
            processStartTimeMs = PROCESS_START_MS,
            sessionPartIdSupplier = { "part-id" },
        )
        args.clock.setCurrentTime(NOW_MS)
        args.eventBus.addHandler(StateDeclaration.KEY) {
            declarations.add(it)
            busOrder.add("declaration")
        }
        args.eventBus.addHandler(StateUpdate.KEY) {
            updates.add(it)
            busOrder.add("update")
        }
        dataSource = ScreenLikeDataSource(args)
    }

    @Test
    fun `capture starts with a declaration and then the default value and no span is ever made`() {
        dataSource.onDataCaptureEnabled()
        dataSource.onPreSessionEnd()
        dataSource.onPostSessionChange()
        dataSource.onStateChange(AppValue("Home"), NOW_MS)

        assertEquals(listOf("declaration", "update", "update"), busOrder)
        val declaration = declarations.single()
        assertEquals("screen-like", declaration.name)
        assertEquals(250, declaration.maxChangesInPart)
        assertEquals(listOf("frames.dropped", "frames.expected"), declaration.attributeKeys)

        val first = updates.first()
        assertSame(declaration, first.declaration)
        assertEquals("Starting", first.value)
        assertTrue(first.generated)
        assertEquals(NOW_MS, first.timeMs)
        assertTrue(args.destination.createdStateTokens.isEmpty())
        assertTrue(dataSource.currentStateAttributes().isEmpty())
    }

    @Test
    fun `before capture is on, a report of the data source itself only adds an undeclared-update tally and a hosted one is turned away`() {
        dataSource.onStateChange(AppValue("Home"), NOW_MS)
        dataSource.onStateChange(AppValue("Settings"), NOW_MS, droppedTransitions = 3)
        assertEquals(emptyList<String>(), busOrder)
        assertFalse(dataSource.onHostedReport("Hosted", NOW_MS))
        assertEquals(
            List(2) { "state_undeclared_update" to AppliedLimitType.DROP },
            (args.telemetryService as FakeInternalTelemetryService).appliedLimits,
        )

        // capture then starts from the default, as if nothing had been reported
        dataSource.onDataCaptureEnabled()
        assertEquals(listOf("declaration", "update"), busOrder)
        assertEquals(listOf("Starting"), updates.map { it.value })
    }

    @Test
    fun `only a report that changes the value is emitted and the same text from the app is another value`() {
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange(MadeUp("Starting"), NOW_MS)
        dataSource.onStateChange(AppValue("Home"), NOW_MS)
        dataSource.onStateChange(AppValue("Home"), NOW_MS)
        dataSource.onStateChange(AppValue("Starting"), NOW_MS)

        assertEquals(listOf("Starting" to true, "Home" to false, "Starting" to false), updates.map { it.value to it.generated })
        assertEquals(AppValue("Starting"), dataSource.getCurrentStateValue())
    }

    @Test
    fun `two long values that only differ beyond the length limit count as the same value`() {
        dataSource.onDataCaptureEnabled()
        val long = "a".repeat(2500)
        dataSource.onStateChange(AppValue(long + "x"), NOW_MS)
        dataSource.onStateChange(AppValue(long + "y"), NOW_MS)

        assertEquals(2, updates.size)
        assertEquals("a".repeat(1997) + "...", updates.last().value)
    }

    @Test
    fun `attributes are gathered for the outgoing value and only when the value really changes`() {
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange(AppValue("Home"), NOW_MS)
        assertEquals(listOf("Starting"), dataSource.collectedFor)
        assertTrue(updates.last().attributes.isEmpty())

        dataSource.onStateChange(AppValue("Home"), NOW_MS)
        assertEquals(listOf("Starting"), dataSource.collectedFor)

        dataSource.onStateChange(AppValue("Cart"), NOW_MS, mapOf("extra" to "1"))
        assertEquals(listOf("Starting", "Home"), dataSource.collectedFor)
        assertEquals(mapOf("frames.dropped" to "Home", "extra" to "1"), updates.last().attributes)
    }

    @Test
    fun `declared drops are forwarded even for a repeated value, in an update without attributes`() {
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange(AppValue("Home"), NOW_MS)
        dataSource.onStateChange(AppValue("Home"), NOW_MS, droppedTransitions = 3)
        assertEquals(listOf("Home", 3), updates.last().let { listOf(it.value, it.droppedChanges) })
        assertTrue(updates.last().attributes.isEmpty())
        // nothing was collected for the repeat, so what accrued is still there for the next real change
        assertEquals(listOf("Starting"), dataSource.collectedFor)

        dataSource.onStateChange(AppValue("Cart"), NOW_MS, mapOf("extra" to "1"), droppedTransitions = 2)
        assertEquals(listOf("Cart", 2), updates.last().let { listOf(it.value, it.droppedChanges) })
        assertTrue(updates.last().attributes.isEmpty())
        // it was collected, which resets it, and then let go
        assertEquals(listOf("Starting", "Home"), dataSource.collectedFor)
    }

    @Test
    fun `a report dated outside the process's lifetime is ignored apart from the drops it declares`() {
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange(AppValue("Home"), NOW_MS)
        val before = updates.size

        dataSource.onStateChange(AppValue("Past"), PROCESS_START_MS - 1)
        dataSource.onStateChange(AppValue("Future"), NOW_MS + 1)
        dataSource.onStateChange(AppValue("Zero"), 0)
        assertEquals(before, updates.size)
        assertEquals(AppValue("Home"), dataSource.getCurrentStateValue())
        assertEquals(List(3) { StateCounts.TIME_OUT_OF_RANGE }, counted())

        // the time is judged before the value, so even a repeat is refused for its time
        dataSource.onStateChange(AppValue("Home"), NOW_MS + 1)
        assertEquals(4, counted().size)

        dataSource.onStateChange(AppValue("Future"), NOW_MS + 5, droppedTransitions = 4)
        val countOnly = updates.last()
        assertEquals(listOf("Home", 4, NOW_MS), listOf(countOnly.value, countOnly.droppedChanges, countOnly.timeMs))

        // dated inside the lifetime the same value goes through, and so do both boundary instants
        dataSource.onStateChange(AppValue("Future"), NOW_MS)
        dataSource.onStateChange(AppValue("Start"), PROCESS_START_MS)
        assertEquals(listOf("Future", "Start"), updates.takeLast(2).map { it.value })
    }

    @Test
    fun `a hosted report is judged like the data source's own and its own value follows it`() {
        assertFalse(dataSource.onHostedReport("Hosted", NOW_MS))
        assertTrue(updates.isEmpty())

        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange(AppValue("Native"), NOW_MS)
        assertTrue(dataSource.onHostedReport("Hosted", NOW_MS - 10))
        val hosted = updates.last()
        assertEquals(listOf<Any>("Hosted", false, NOW_MS - 10), listOf(hosted.value, hosted.generated, hosted.timeMs))
        assertEquals(mapOf("frames.dropped" to "Native"), hosted.attributes)

        // a repeat from the hosted side is not emitted, and the native value reported again is now a change
        assertTrue(dataSource.onHostedReport("Hosted", NOW_MS))
        dataSource.onStateChange(AppValue("Native"), NOW_MS)
        assertEquals(listOf("Starting", "Native", "Hosted", "Native"), updates.map { it.value })

        // a hosted value is the app's own even when it reads like one the SDK makes up
        assertTrue(dataSource.onHostedReport("Starting", NOW_MS))
        assertFalse(updates.last().generated)

        // a hosted report dated after the present is this state's to turn down: it is taken, tallied as a bad time, and changes
        // nothing
        val telemetry = args.telemetryService as FakeInternalTelemetryService
        val emitted = updates.size
        assertTrue(dataSource.onHostedReport("Later", NOW_MS + 1))
        assertEquals(emitted, updates.size)
        assertEquals(listOf("state_change_time" to AppliedLimitType.DROP), telemetry.appliedLimits)
    }

    @Test
    fun `a state that takes no hosted reports ignores one and nothing reports with the newer model off`() {
        val plain = PlainDataSource(args)
        plain.onDataCaptureEnabled()
        val before = updates.size
        assertFalse(plain.onHostedReport("anything", NOW_MS))
        assertEquals(before, updates.size)

        val off = ScreenLikeDataSource(FakeInstrumentationArgs(sessionPartIdSupplier = { "part-id" }))
        off.onDataCaptureEnabled()
        assertFalse(off.onHostedReport("Hosted", NOW_MS))
    }

    @Test
    fun `the last update emitted is the value held however reports interleave`() {
        dataSource.onDataCaptureEnabled()
        val threads = 4
        val perThread = 500
        val start = CountDownLatch(1)
        val workers = (0 until threads).map { t ->
            thread {
                start.await()
                repeat(perThread) { dataSource.onStateChange(AppValue("t$t-$it"), NOW_MS) }
            }
        }
        start.countDown()
        workers.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }

        assertEquals(dataSource.getCurrentStateValue().toString(), updates.last().value)
        // no two neighbouring updates repeat a value, which they would if a comparison and its emit were not one step
        assertTrue(updates.zipWithNext().none { (a, b) -> a.value == b.value })
        assertEquals(threads * perThread + 1, updates.size)
    }

    @Test
    fun `unusable hosted text has a counter of its own, which also wins over an out-of-range time`() {
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange(AppValue("Native"), NOW_MS)
        val emitted = updates.size

        // the state does take hosted reports, so the report is its own to turn down
        assertTrue(dataSource.onHostedReport(UNUSABLE_TEXT, NOW_MS))
        // with a time that is also out of range, the text is still what the report is turned down for
        assertTrue(dataSource.onHostedReport(UNUSABLE_TEXT, NOW_MS + 1))

        assertEquals(emitted, updates.size)
        assertEquals(AppValue("Native"), dataSource.getCurrentStateValue())
        assertEquals(List(2) { "state_hosted_value" }, counted())
    }

    private fun counted(): List<String> = (args.telemetryService as FakeInternalTelemetryService).appliedLimits.map {
        it.first
    }

    private data class AppValue(val text: String) {
        override fun toString(): String = text
    }

    private data class MadeUp(val text: String) : SystemStateValue {
        override fun toString(): String = text
    }

    private class ScreenLikeState(initialValue: Any) : State<Any>(initialValue, "screen-like")

    private class PlainState(initialValue: Any) : State<Any>(initialValue, "plain")

    private class ScreenLikeDataSource(args: InstrumentationArgs) : StateDataSource<Any>(
        args = args,
        stateTypeFactory = ::ScreenLikeState,
        defaultValue = MadeUp("Starting"),
        maxTransitions = 250,
        changeAttributeKeys = listOf("frames.dropped", "frames.expected"),
    ) {
        val collectedFor = ArrayList<String>()

        override val takesHostedReports: Boolean = true

        override fun hostedValue(text: String): Any? = if (text == UNUSABLE_TEXT) null else AppValue(text)

        override fun outgoingValueAttributes(value: Any): Map<String, String> {
            collectedFor.add(value.toString())
            return if (value is MadeUp) emptyMap() else mapOf("frames.dropped" to value.toString())
        }
    }

    private class PlainDataSource(args: InstrumentationArgs) : StateDataSource<Any>(
        args = args,
        stateTypeFactory = ::PlainState,
        defaultValue = "unknown",
    )

    private companion object {
        const val UNUSABLE_TEXT = "not a screen"
        const val PROCESS_START_MS = 1_000_000L
        const val NOW_MS = 1_500_000L
    }
}
