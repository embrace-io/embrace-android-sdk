package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.declaration.StateChannels
import io.embrace.android.embracesdk.internal.state.declaration.StateDeclaration
import io.embrace.android.embracesdk.internal.state.declaration.StateUpdate
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

internal class StateReporterTest {

    private lateinit var clock: FakeClock
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var eventBus: EventBus
    private val declarations = mutableListOf<StateDeclaration>()
    private val updates = mutableListOf<StateUpdate>()

    @Before
    fun setUp() {
        clock = FakeClock(currentTime = NOW_MS)
        telemetryService = FakeInternalTelemetryService()
        eventBus = EventBus(FakeErrorHandler()).apply {
            addHandler(StateChannels.DECLARATIONS) { declarations.add(it) }
            addHandler(StateChannels.UPDATES) { updates.add(it) }
        }
        declarations.clear()
        updates.clear()
    }

    @Test
    fun `starting declares the state once and gives it its first value`() {
        val reporter = reporter(firstValue = "unknown")
        reporter.start()
        reporter.start()

        assertEquals(listOf(NAME), declarations.map { it.name })
        assertEquals(listOf(StateValue("unknown", false)), updates.map { it.value })
        assertSame(declarations.single(), updates.single().declaration)
        assertEquals("unknown", reporter.currentValue())
    }

    @Test
    fun `empty initial value defers registration to the first non-empty report`() {
        val reporter = reporter(firstValue = "")
        reporter.start()
        assertEquals(emptyList<StateDeclaration>(), declarations)
        assertNull(reporter.currentValue())
        assertEquals(listOf("state_hosted_value"), counts())

        reporter.report("", NOW_MS, emptyMap(), droppedChanges = 2)
        reporter.report("first", NOW_MS, emptyMap(), droppedChanges = 1)

        assertEquals(listOf(NAME), declarations.map { it.name })
        // the drops of the empty report wait for the first value
        assertEquals(listOf("first" to 3), updates.map { it.value.text to it.droppedChanges })
        assertEquals(listOf("state_hosted_value", "state_hosted_value"), counts())
    }

    @Test
    fun `a report outside the clock changes nothing and passes its drops on as a repeat timed now`() {
        val reporter = reporter(firstValue = "unknown").apply { start() }
        clock.tick(10)
        reporter.report("early", PROCESS_START_MS - 1, emptyMap(), droppedChanges = 2)
        reporter.report("late", clock.now() + 1, emptyMap(), droppedChanges = 0)

        assertEquals(listOf("unknown" to 0, "unknown" to 2), updates.map { it.value.text to it.droppedChanges })
        assertEquals(clock.now(), updates.last().timestampMs)
        assertEquals("unknown", reporter.currentValue())
        assertEquals(listOf("state_change_time", "state_change_time"), counts())
    }

    @Test
    fun `a report before capture starts is discarded with its drops and counted`() {
        val reporter = reporter(firstValue = "unknown")
        reporter.report("first", NOW_MS, emptyMap(), droppedChanges = 4)
        reporter.start()

        assertEquals(listOf("unknown" to 0), updates.map { it.value.text to it.droppedChanges })
        assertEquals(listOf("state_undeclared_update"), counts())
    }

    @Test
    fun `a repeat emits only when it carries drops and a change carries what the value it leaves gathered`() {
        val reporter = reporter(firstValue = "a", outgoing = { mapOf("left" to it) }).apply { start() }
        reporter.report("a", NOW_MS, emptyMap(), droppedChanges = 0)
        reporter.report("a", NOW_MS, emptyMap(), droppedChanges = 3)
        reporter.report("b", NOW_MS, mapOf("given" to "x"), droppedChanges = 0)

        assertEquals(listOf("a" to 0, "a" to 3, "b" to 0), updates.map { it.value.text to it.droppedChanges })
        assertEquals(mapOf("left" to "a", "given" to "x"), updates.last().attributes)
        assertEquals("b", reporter.currentValue())
    }

    @Test
    fun `drops held past the largest count stop there`() {
        val reporter = reporter(firstValue = "").apply { start() }
        reporter.report("", NOW_MS, emptyMap(), droppedChanges = Int.MAX_VALUE)
        reporter.report("", NOW_MS, emptyMap(), droppedChanges = 5)
        reporter.report("first", NOW_MS, emptyMap(), droppedChanges = 5)

        assertEquals(Int.MAX_VALUE, updates.single().droppedChanges)
    }

    @Test
    fun `a hosted report is judged as the state's own reports are and never marked as generated`() {
        val reporter = reporter(firstValue = "unknown", hosted = {
            it.takeUnless { text -> text == "refused" }
        }).apply { start() }
        val receiver = checkNotNull(declarations.single().hostedReceiver)
        receiver.report("", NOW_MS)
        receiver.report("refused", NOW_MS)
        receiver.report("from-the-host", NOW_MS - 5)

        assertEquals(listOf("unknown", "from-the-host"), updates.map { it.value.text })
        assertEquals(StateValue("from-the-host", false), updates.last().value)
        assertEquals(NOW_MS - 5, updates.last().timestampMs)
        assertEquals(listOf("state_hosted_value", "state_hosted_value"), counts())
    }

    @Test
    fun `states without hosted support declare no receiver`() {
        reporter(firstValue = "unknown").start()
        assertNull(declarations.single().hostedReceiver)
    }

    private fun reporter(
        firstValue: String,
        outgoing: (String) -> Map<String, String> = { emptyMap() },
        hosted: ((String) -> String?)? = null,
    ) = StateReporter(
        name = NAME,
        changeLimit = 100,
        attributeKeys = listOf("left", "given"),
        firstValue = firstValue,
        eventBus = eventBus,
        clock = clock,
        processStartTimeMs = PROCESS_START_MS,
        telemetryService = telemetryService,
        outgoingAttributes = outgoing,
        hostedValue = hosted,
    )

    private fun counts(): List<String> = telemetryService.appliedLimits.map { it.first }

    private companion object {
        const val NAME = "test-state"
        const val PROCESS_START_MS = 1_000_000L
        const val NOW_MS = 1_000_500L
    }
}
