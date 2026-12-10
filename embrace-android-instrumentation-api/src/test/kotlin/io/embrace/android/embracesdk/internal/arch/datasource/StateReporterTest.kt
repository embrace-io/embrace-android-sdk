package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.model.StateDeclaration
import io.embrace.android.embracesdk.internal.state.model.StateUpdate
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

internal class StateReporterTest {

    private lateinit var clock: FakeClock
    private lateinit var telemetry: FakeInternalTelemetryService
    private lateinit var eventBus: EventBus
    private lateinit var declarations: MutableList<StateDeclaration>
    private lateinit var updates: MutableList<StateUpdate>
    private lateinit var source: FakeReportedState
    private lateinit var reporter: StateReporter<String>

    @Before
    fun setUp() {
        clock = FakeClock(NOW_MS)
        telemetry = FakeInternalTelemetryService()
        eventBus = EventBus(FakeErrorHandler())
        declarations = CopyOnWriteArrayList()
        updates = CopyOnWriteArrayList()
        // everything a reporter does reaches the bus, and nothing else
        eventBus.addHandler(StateDeclaration.KEY) { declarations.add(it) }
        eventBus.addHandler(StateUpdate.KEY) { updates.add(it) }
        source = FakeReportedState()
        reporter = reporter()
    }

    @Test
    fun `capture starts with the declaration and then the first value timed now`() {
        reporter.start("unknown")
        reporter.start("again")

        val declaration = declarations.single()
        assertEquals("test-state", declaration.name)
        assertEquals(100, declaration.changeLimit)
        assertEquals(listOf("frames"), declaration.attributeKeys)
        val first = updates.single()
        assertSame(declaration, first.declaration)
        assertEquals("unknown", first.value.text)
        assertEquals(NOW_MS, first.timestampMs)
        assertTrue(first.attributes.isEmpty())
        assertEquals(0, first.reportedDrops)
        assertTrue(counts().isEmpty())
    }

    @Test
    fun `a value invented by the SDK is marked as generated and any other is not`() {
        source.generatedValues += "Initializing"
        reporter.start("Initializing")
        reporter.report("Home", NOW_MS, reportedDrops = 0)

        assertEquals(listOf(true, false), updates.map { it.value.generated })
    }

    @Test
    fun `a report arriving ahead of capture's start is discarded with its drops and counted`() {
        reporter.report("wifi", NOW_MS, reportedDrops = 3)
        reporter.start("unknown")

        assertEquals(listOf(StateCount.UNDECLARED_UPDATE), counts())
        assertEquals(0, updates.single().reportedDrops)
    }

    @Test
    fun `a repeat is not emitted unless it brings drops and then it carries no attributes`() {
        reporter.start("wifi")
        reporter.report("wifi", NOW_MS, reportedDrops = 0)
        reporter.report("wifi", NOW_MS - 5, reportedDrops = 2)

        assertEquals(2, updates.size)
        assertEquals("wifi", updates[1].value.text)
        assertEquals(NOW_MS - 5, updates[1].timestampMs)
        assertEquals(2, updates[1].reportedDrops)
        assertTrue(updates[1].attributes.isEmpty())
        assertTrue(source.gathered.isEmpty())
    }

    @Test
    fun `two values equal up to the maximum length count as one value`() {
        val head = "a".repeat(2000)
        reporter.start(head + "x")
        reporter.report(head + "y", NOW_MS, reportedDrops = 0)

        assertEquals(1, updates.size)
    }

    @Test
    fun `an update carries the supplied timestamp and the outgoing value's attributes`() {
        reporter.start("Home")
        reporter.report("Cart", NOW_MS - 30, reportedDrops = 0)

        assertEquals(listOf("Home"), source.gathered)
        assertEquals("Cart", updates[1].value.text)
        assertEquals(NOW_MS - 30, updates[1].timestampMs)
        assertEquals(mapOf("frames" to "of Home"), updates[1].attributes)
        assertEquals("Cart", reporter.currentValue())
    }

    @Test
    fun `a change that brings drops gathers the attributes and lets them go`() {
        reporter.start("Home")
        reporter.report("Cart", NOW_MS, reportedDrops = 4)
        reporter.report("Pay", NOW_MS, reportedDrops = 0)

        assertEquals(listOf("Home", "Cart"), source.gathered)
        assertTrue(updates[1].attributes.isEmpty())
        assertEquals(4, updates[1].reportedDrops)
        assertEquals(mapOf("frames" to "of Cart"), updates[2].attributes)
    }

    @Test
    fun `an empty text is refused and counted, leaving the value as it was, while its drops still arrive`() {
        reporter.start("wifi")
        clock.tick(10)
        reporter.report("", NOW_MS, reportedDrops = 2)

        assertEquals(listOf(StateCount.HOSTED_VALUE), counts())
        assertEquals("wifi", reporter.currentValue())
        val drops = updates[1]
        assertEquals("wifi", drops.value.text)
        assertEquals(NOW_MS + 10, drops.timestampMs)
        assertEquals(2, drops.reportedDrops)
        assertTrue(drops.attributes.isEmpty())
    }

    @Test
    fun `timestamps outside process start to now are rejected without side effects`() {
        reporter.start("wifi")
        reporter.report("none", PROCESS_START_MS - 1, reportedDrops = 0)
        reporter.report("none", NOW_MS + 1, reportedDrops = 0)
        // the time is checked ahead of the value, so a repeated value timed like that is refused for its time
        reporter.report("wifi", NOW_MS + 1, reportedDrops = 0)

        assertEquals(List(3) { StateCount.CHANGE_TIME }, counts())
        assertEquals(1, updates.size)
        assertEquals("wifi", reporter.currentValue())
        assertTrue(source.gathered.isEmpty())

        // the same value, once its time is acceptable, does count as a change
        reporter.report("none", PROCESS_START_MS, reportedDrops = 0)
        reporter.report("wifi", NOW_MS, reportedDrops = 0)
        assertEquals(listOf("wifi", "none", "wifi"), updates.map { it.value.text })
    }

    @Test
    fun `a time-rejected report still forwards its drop count via an update that repeats the current value`() {
        reporter.start("wifi")
        clock.tick(5)
        reporter.report("none", 0, reportedDrops = 7)

        assertEquals(listOf(StateCount.CHANGE_TIME), counts())
        assertEquals("wifi", updates[1].value.text)
        assertEquals(NOW_MS + 5, updates[1].timestampMs)
        assertEquals(7, updates[1].reportedDrops)
    }

    @Test
    fun `starting with an empty string defers the declaration until a non-empty report arrives`() {
        val hosted = reporter(takesHostedReports = true)
        hosted.start("")

        assertTrue(declarations.isEmpty())
        assertEquals(listOf(StateCount.HOSTED_VALUE), counts())

        // drops reported while the state has no value are held back for its first
        hosted.report("", NOW_MS, reportedDrops = 2)
        hosted.report("Home", NOW_MS + 1, reportedDrops = 1)
        assertTrue(declarations.isEmpty())
        assertTrue(updates.isEmpty())
        assertEquals(listOf(StateCount.HOSTED_VALUE, StateCount.HOSTED_VALUE, StateCount.CHANGE_TIME), counts())

        hosted.report("Home", NOW_MS - 20, reportedDrops = 4)
        assertEquals(1, declarations.size)
        assertNotNull(declarations.single().hostedReports)
        val first = updates.single()
        assertEquals("Home", first.value.text)
        assertEquals(NOW_MS - 20, first.timestampMs)
        assertEquals(7, first.reportedDrops)
        assertTrue(first.attributes.isEmpty())
    }

    @Test
    fun `a state closed to hosted reports declares no receiver for one`() {
        reporter.start("wifi")

        assertNull(declarations.single().hostedReports)
    }

    @Test
    fun `a hosted report is judged like the data source's own and is never marked as generated`() {
        val hosted = reporter(takesHostedReports = true)
        source.generatedValues += "Home"
        hosted.start("Initializing")
        val receiver = declarations.single().hostedReports!!

        receiver.onHostedReport("Home", NOW_MS - 3)
        receiver.onHostedReport("Home", NOW_MS)

        assertEquals(2, updates.size)
        val update = updates[1]
        assertEquals("Home", update.value.text)
        assertFalse(update.value.generated)
        assertEquals(NOW_MS - 3, update.timestampMs)
        assertEquals(mapOf("frames" to "of Initializing"), update.attributes)
        assertEquals("Home", hosted.currentValue())

        // the reporter's cached value was replaced by the hosted one, so re-reporting the earlier value is no repeat
        hosted.report("Initializing", NOW_MS, reportedDrops = 0)
        assertEquals("Initializing", updates[2].value.text)
        assertTrue(counts().isEmpty())
    }

    @Test
    fun `text validation runs ahead of the timestamp check for hosted reports`() {
        val hosted = reporter(takesHostedReports = true)
        source.refusedHostedTexts += "not-a-screen"
        hosted.start("Home")
        val receiver = declarations.single().hostedReports!!

        receiver.onHostedReport("", NOW_MS)
        receiver.onHostedReport("not-a-screen", NOW_MS)
        receiver.onHostedReport("", NOW_MS + 1_000)
        receiver.onHostedReport("not-a-screen", 0)

        assertEquals(List(4) { StateCount.HOSTED_VALUE }, counts())
        assertEquals(1, updates.size)
        assertEquals("Home", hosted.currentValue())
    }

    @Test
    fun `a hosted report with an unacceptable time adds to the count of reports refused for their time`() {
        val hosted = reporter(takesHostedReports = true)
        hosted.start("Home")

        declarations.single().hostedReports!!.onHostedReport("Cart", NOW_MS + 1)

        assertEquals(listOf(StateCount.CHANGE_TIME), counts())
        assertEquals("Home", hosted.currentValue())
    }

    @Test
    fun `the last update emitted under racing reports is the value the reporter holds`() {
        reporter.start("start")
        val go = CountDownLatch(1)
        val threads = (0 until 6).map { thread ->
            Thread {
                go.await()
                repeat(300) { reporter.report("value-$thread-$it", NOW_MS, reportedDrops = 0) }
            }.apply { start() }
        }
        go.countDown()
        threads.forEach(Thread::join)

        assertEquals(1 + 6 * 300, updates.size)
        assertEquals(reporter.currentValue(), updates.last().value.text)
    }

    private fun reporter(takesHostedReports: Boolean = false) = StateReporter(
        name = "test-state",
        changeLimit = 100,
        attributeKeys = listOf("frames"),
        takesHostedReports = takesHostedReports,
        source = source,
        eventBus = eventBus,
        clock = clock,
        telemetry = telemetry,
        processStartTimeMs = PROCESS_START_MS,
    )

    private fun counts(): List<StateCount> = telemetry.appliedLimits.map { (name, _) ->
        StateCount.entries.single { it.telemetryName == name }
    }

    private class FakeReportedState : ReportedState<String> {
        val generatedValues = mutableSetOf<String>()
        val refusedHostedTexts = mutableSetOf<String>()
        val gathered = CopyOnWriteArrayList<String>()

        override fun textOf(value: String): String = value

        override fun isGenerated(value: String): Boolean = value in generatedValues

        override fun attributesOfValueBeingLeft(value: String): Map<String, String> {
            gathered.add(value)
            return mapOf("frames" to "of $value")
        }

        override fun hostedValueOf(text: String): String? = text.takeIf { it !in refusedHostedTexts }
    }

    private companion object {
        const val NOW_MS = 1_700_000_000_000L
        const val PROCESS_START_MS = NOW_MS - 60_000
    }
}
