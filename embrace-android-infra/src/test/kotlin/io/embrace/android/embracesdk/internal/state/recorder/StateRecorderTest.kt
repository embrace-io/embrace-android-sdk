package io.embrace.android.embracesdk.internal.state.recorder

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeStateJournal
import io.embrace.android.embracesdk.fakes.FakeStateReplay
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateLimits
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.journal.StateChangeCount
import io.embrace.android.embracesdk.internal.state.journal.StateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateRecordSettlement
import io.embrace.android.embracesdk.internal.state.journal.StateValue
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.utils.event.EventBus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal class StateRecorderTest {

    private lateinit var clock: FakeClock
    private lateinit var telemetry: FakeInternalTelemetryService
    private lateinit var bus: EventBus
    private lateinit var recorder: StateRecorder

    @Before
    fun setUp() {
        clock = FakeClock()
        telemetry = FakeInternalTelemetryService()
        bus = EventBus(FakeErrorHandler())
        recorder = StateRecorder(clock, telemetry) { PROCESS }
        recorder.listenTo(bus)
    }

    @Test
    fun `all states share one sequence and one snapshot`() {
        val network = declare("network")
        val screen = declare("screen-automatic")
        assertEquals(0L, recorder.current().sequence)
        assertEquals(0, recorder.current().size)

        // the second state declared is the first to get a value, so it comes first
        report(screen, "Initializing", generated = true)
        report(network, "unknown")
        report(screen, "Home")

        val snapshot = recorder.current()
        assertEquals(3L, snapshot.sequence)
        assertEquals(listOf("screen-automatic", "network"), List(snapshot.size, snapshot::nameAt))
        assertEquals("Home", snapshot.valueAt(snapshot.indexOf("screen-automatic")))
        assertEquals("unknown", snapshot.valueAt(snapshot.indexOf("network")))
        assertEquals(-1, snapshot.indexOf("power"))
        assertEquals("screen-automatic=Home;network=unknown", snapshot.packed())
        assertTrue(telemetry.appliedLimits.isEmpty())
    }

    @Test
    fun `packed format escapes delimiters and distinguishes generated values`() {
        val screen = declare("screen-automatic")
        val other = declare("other")
        report(screen, "Initializing", generated = true)
        report(other, "a=b;c~d\\e")
        assertEquals("screen-automatic~Initializing;other=a\\=b\\;c\\~d\\\\e", recorder.current().packed())

        // the same text given by the app is another value, so it is a change
        report(screen, "Initializing", generated = false)
        assertEquals(3L, recorder.current().sequence)
        assertFalse(recorder.current().isGeneratedAt(0))
    }

    @Test
    fun `repeated value gets no sequence and is only valid with a drop count`() {
        val network = declare("network")
        val journal = openJournal()
        report(network, "wifi")

        report(network, "wifi")
        assertEquals(1L, recorder.current().sequence)
        assertEquals(listOf(StateCount.REPEAT.telemetryName to AppliedLimitType.DROP), telemetry.appliedLimits)

        report(network, "wifi", dropped = 3)
        assertEquals(1L, recorder.current().sequence)
        assertEquals(1, telemetry.appliedLimits.size)

        recorder.switchJournal(null, 0)
        assertEquals(1, journal.changes.size)
        val tally = checkNotNull(journal.close).tallies.single()
        assertEquals("network", tally.name)
        assertEquals(3, tally.reportedDrops)
        assertEquals(0, tally.refusedChanges)
        // nothing was rejected, so no final value is recorded
        assertNull(tally.finalValue)
        assertNull(tally.finalSequence)
        assertNull(tally.changeLimit)
        assertEquals(0, checkNotNull(journal.close).refusedChanges)
    }

    @Test
    fun `updates referencing an unregistered declaration instance are ignored`() {
        val journal = openJournal()
        val replay = FakeStateReplay().also { recorder.replay = it }

        report(StateDeclaration("ghost", 100, emptyList(), null), "value")
        val network = declare("network")
        // a second declaration of a taken name, and the updates that carry it
        val impostor = declare("network")
        report(impostor, "wifi")
        listOf("", "Network", "net work", "net.work", "n".repeat(StateLimits.MAX_NAME_LENGTH + 1)).forEach { name ->
            report(declare(name), "value")
        }

        assertEquals(0L, recorder.current().sequence)
        assertEquals(0, recorder.current().size)
        assertTrue(journal.changes.isEmpty())
        assertTrue(replay.listedChanges.isEmpty())
        assertEquals(6, countOf(StateCount.DECLARATION))
        assertEquals(7, countOf(StateCount.UNDECLARED_UPDATE))

        // names at the edges of what is allowed are taken
        report(declare("n".repeat(StateLimits.MAX_NAME_LENGTH)), "value")
        report(declare("a-1"), "value")
        report(network, "wifi")
        assertEquals(3L, recorder.current().sequence)
    }

    @Test
    fun `changes without an open journal are tallied per state and reported at the next opening`() {
        val network = declare("network")
        val power = declare("power")
        val replay = FakeStateReplay().also { recorder.replay = it }
        report(network, "unknown")
        report(network, "wifi")
        report(power, "normal")

        val first = openJournal(partStartTimeMs = 50)
        val opening = checkNotNull(first.opening)
        assertEquals(PROCESS, opening.processIdentifier)
        assertEquals(3L, opening.sequence)
        assertEquals(50L, opening.partStartTimeMs)
        assertEquals(listOf(StateValue("network", "wifi", false), StateValue("power", "normal", false)), opening.values)
        assertEquals(listOf(StateChangeCount("network", 2), StateChangeCount("power", 1)), opening.notInSessionCounts)
        assertTrue(first.changes.isEmpty())
        assertTrue(replay.listedChanges.isEmpty())
        assertEquals(1, replay.openedParts.size)

        report(network, "none")
        recorder.switchJournal(null, 0)
        assertEquals(listOf(4L), first.changes.map { it.sequence })
        assertEquals(4L, checkNotNull(first.close).sequence)

        // after the last journal a change still moves the number and the value
        report(power, "low")
        report(power, "normal")
        assertEquals(6L, recorder.current().sequence)

        val second = openJournal()
        val reopening = checkNotNull(second.opening)
        assertEquals(listOf(StateChangeCount("power", 2)), reopening.notInSessionCounts)
        // where one journal closed plus what was counted between is where the next opens
        assertEquals(checkNotNull(first.close).sequence + 2, reopening.sequence)

        // counts are reported once, to the first journal that opens
        val third = openJournal()
        assertTrue(checkNotNull(third.opening).notInSessionCounts.isEmpty())
        assertTrue(telemetry.appliedLimits.isEmpty())
    }

    @Test
    fun `journal opened on an empty snapshot starts at sequence zero and records initial values as changes`() {
        val replay = FakeStateReplay().also { recorder.replay = it }
        val journal = openJournal()
        val opening = checkNotNull(journal.opening)
        assertEquals(0L, opening.sequence)
        assertTrue(opening.values.isEmpty())
        assertTrue(opening.notInSessionCounts.isEmpty())
        assertTrue(replay.openedParts.isEmpty())
        assertNull(journal.settlements.single())

        val network = declare("network", limit = 1)
        report(network, "unknown")
        report(network, "wifi")
        // the first value is a listed change like any other, so it uses the state's limit
        assertEquals(listOf(1L), journal.changes.map { it.sequence })
        assertEquals(1, countOf(StateCount.CHANGE_LIMIT))
        assertNull(replay.listedChanges.single().previousValue)
    }

    @Test
    fun `per-state limit overflow still sequences and applies changes but stops journaling them`() {
        val network = declare("network", limit = 2)
        val screen = declare("screen-automatic")
        val journal = openJournal()
        report(network, "wifi", time = 10)
        report(network, "none", time = 11)
        report(screen, "Home", time = 12)
        report(network, "wan", time = 13)
        report(screen, "Cart", time = 14)
        report(network, "wifi", time = 15)

        assertEquals(listOf(1L, 2L, 3L, 5L), journal.changes.map { it.sequence })
        val limit = journal.limits.single()
        assertEquals("network", limit.name)
        assertEquals(2, limit.limit)
        assertEquals(4L, limit.sequence)
        assertEquals(13L, limit.timestampMs)
        // the limit is written before anything listed after the refusal
        assertTrue(journal.records.indexOf(limit) < journal.records.indexOf(journal.changes.last()))
        assertEquals(2, countOf(StateCount.CHANGE_LIMIT))

        val snapshot = recorder.current()
        assertEquals(6L, snapshot.sequence)
        assertEquals("wifi", snapshot.valueAt(snapshot.indexOf("network")))

        recorder.switchJournal(null, 0)
        val close = checkNotNull(journal.close)
        assertEquals(6L, close.sequence)
        assertEquals(2, close.refusedChanges)
        assertNull(close.globalLimit)
        val tally = close.tallies.single()
        assertEquals("network", tally.name)
        assertEquals(2, tally.refusedChanges)
        assertEquals(0, tally.reportedDrops)
        assertEquals(2, tally.changeLimit)
        assertEquals(StateValue("network", "wifi", false), tally.finalValue)
        assertEquals(6L, tally.finalSequence)

        // the next journal counts from nothing
        val next = openJournal()
        report(network, "none")
        assertEquals(listOf(7L), next.changes.map { it.sequence })
    }

    @Test
    fun `global limit applies regardless of a higher per-state limit`() {
        val busy = declare("busy", limit = StateLimits.GLOBAL_CHANGE_LIMIT + 10)
        val capped = declare("capped", limit = 1)
        val journal = openJournal()
        report(capped, "a")
        // refused by its own limit, so it takes no place among the changes listed across states
        report(capped, "b")
        repeat(StateLimits.GLOBAL_CHANGE_LIMIT + 1) { report(busy, "value-$it") }

        assertEquals(StateLimits.GLOBAL_CHANGE_LIMIT, journal.changes.size)
        assertEquals(2, countOf(StateCount.GLOBAL_CHANGE_LIMIT))
        assertEquals(1, countOf(StateCount.CHANGE_LIMIT))
        val global = journal.limits.single { it.name == null }
        assertEquals(StateLimits.GLOBAL_CHANGE_LIMIT, global.limit)
        assertEquals(StateLimits.GLOBAL_CHANGE_LIMIT + 2L, global.sequence)

        recorder.switchJournal(null, 0)
        val close = checkNotNull(journal.close)
        assertEquals(StateLimits.GLOBAL_CHANGE_LIMIT, close.globalLimit)
        assertEquals(3, close.refusedChanges)
        val busyTally = close.tallies.single { it.name == "busy" }
        assertEquals(2, busyTally.refusedChanges)
        // its own limit refused nothing
        assertNull(busyTally.changeLimit)
        assertEquals("value-${StateLimits.GLOBAL_CHANGE_LIMIT}", busyTally.finalValue?.value)
        assertEquals(1, close.tallies.single { it.name == "capped" }.changeLimit)
    }

    @Test
    fun `only declared attribute keys are kept and none on initial values or after drops`() {
        val longKey = "k".repeat(StateLimits.MAX_ATTRIBUTE_KEY_LENGTH + 5)
        val screen = declare("screen-automatic", keys = listOf("frames.dropped", "frames.expected", longKey))
        val journal = openJournal()
        val attributes = linkedMapOf(
            "frames.expected" to "v".repeat(StateLimits.MAX_VALUE_LENGTH + 1),
            "other" to "x",
            "emb.app.state.new_value" to "spoof",
            "frames.dropped" to "1",
            // the same key as the one declared once both are cut, twice
            longKey + "a" to "first",
            longKey + "b" to "second",
        )
        report(screen, "Home", attributes = attributes)
        report(screen, "Cart", attributes = attributes)
        report(screen, "Pay", attributes = attributes, dropped = 1)

        val (first, second, third) = journal.changes
        assertTrue(first.attributes.isEmpty())
        val cutKey = "k".repeat(StateLimits.MAX_ATTRIBUTE_KEY_LENGTH - 3) + "..."
        assertEquals(
            listOf("frames.expected", "v".repeat(StateLimits.MAX_VALUE_LENGTH - 3) + "...", "frames.dropped", "1", cutKey, "first"),
            second.attributes,
        )
        assertTrue(third.attributes.isEmpty())
    }

    @Test
    fun `hand-over failure stops journaling without failing the reporter`() {
        val network = declare("network")
        val replay = FakeStateReplay().also { recorder.replay = it }
        val journal = openJournal()
        report(network, "wifi")
        journal.accepting = false

        report(network, "none")
        report(network, "wan")

        assertEquals(listOf(1L), journal.changes.map { it.sequence })
        assertEquals(1, countOf(StateCount.JOURNAL_STOPPED))
        assertEquals("wan", recorder.current().valueAt(0))
        assertEquals(3L, recorder.current().sequence)
        // the event of the change that could not be handed over is given up, and no later change makes one
        assertEquals(2, replay.listedChanges.size)
        assertEquals(listOf(false), replay.settled)

        // after a stop, changes are neither journaled nor tallied as out-of-session, and close is not handed over
        journal.accepting = true
        val next = openJournal()
        assertNull(journal.close)
        assertTrue(checkNotNull(next.opening).notInSessionCounts.isEmpty())
        assertEquals(1, telemetry.appliedLimits.size)
    }

    @Test
    fun `stopped journal receives no further records and failed boundary records are counted`() {
        val network = declare("network")
        val journal = openJournal()
        report(network, "wifi")
        journal.stopped = true
        report(network, "none")
        recorder.switchJournal(null, 0)
        assertEquals(1, journal.changes.size)
        assertNull(journal.close)
        assertTrue(telemetry.appliedLimits.isEmpty())

        recorder.switchJournal(FakeStateJournal(accepting = false), 0)
        assertEquals(1, countOf(StateCount.JOURNAL_STOPPED))

        val closing = openJournal()
        closing.accepting = false
        recorder.switchJournal(null, 0)
        assertEquals(2, countOf(StateCount.JOURNAL_STOPPED))
    }

    @Test
    fun `replay receives journaled changes with previous values and skipped events are counted`() {
        val network = declare("network", limit = 2)
        val replay = FakeStateReplay().also { recorder.replay = it }
        report(network, "unknown")
        val journal = openJournal(partStartTimeMs = 77)
        assertEquals(77L, replay.openedParts.single().first)
        assertEquals(1L, replay.openedParts.single().second.sequence)

        report(network, "wifi", generated = true)
        report(network, "none")
        // refused by the limit, so no event
        report(network, "wan")
        val (first, second) = replay.listedChanges
        assertEquals("unknown", first.previousValue)
        assertFalse(first.previousGenerated)
        assertEquals(2L, first.after.sequence)
        assertEquals("wifi", second.previousValue)
        assertTrue(second.previousGenerated)
        assertEquals(2, replay.listedChanges.size)
        journal.settleAll()
        assertEquals(listOf(true, true, true), replay.settled)

        recorder.switchJournal(null, 0)
        val next = openJournal()
        replay.full = true
        report(network, "wifi")
        assertEquals(1, next.changes.size)
        assertNull(next.settlements.last())
        assertEquals(1, countOf(StateCount.CHANGE_EVENT))
    }

    @Test
    fun `timestamps resolve to the matching snapshot within the retained history`() {
        val network = declare("network")
        val start = clock.now()
        assertSame(StateSnapshot.EMPTY, recorder.at(start - 1))

        clock.tick(10)
        report(network, "a")
        report(network, "b")
        clock.tick(10)
        report(network, "c")

        assertEquals(0L, recorder.at(start + 9)?.sequence)
        // equal timestamps resolve to the newest snapshot
        assertEquals(2L, recorder.at(start + 10)?.sequence)
        assertEquals(2L, recorder.at(start + 19)?.sequence)
        assertEquals(3L, recorder.at(start + 20)?.sequence)
        assertSame(recorder.current(), recorder.at(start + 1_000))

        // the snapshot with no values is among those kept until enough changes push it out
        repeat(StateLimits.WINDOW_SIZE - 4) { report(network, "more-$it") }
        assertEquals(StateLimits.WINDOW_SIZE - 1L, recorder.current().sequence)
        assertEquals(0L, recorder.at(start)?.sequence)

        clock.tick(10)
        report(network, "last")
        assertNull(recorder.at(start))
        assertNull(recorder.at(start + 9))
        assertEquals(StateLimits.WINDOW_SIZE - 1L, recorder.at(start + 29)?.sequence)
        // after more changes than are kept, an old time is unknown and never given the oldest kept
        repeat(StateLimits.WINDOW_SIZE) { report(network, "burst-$it") }
        assertNull(recorder.at(start + 29))
    }

    @Test
    fun `hosted reports are delivered only to states with a receiver`() {
        val received = mutableListOf<Pair<String, Long>>()
        bus.emit(StateDeclaration.KEY, StateDeclaration("screen-automatic", 1000, emptyList()) { value, time -> received += value to time })
        declare("network")

        recorder.reportHosted("screen-automatic", "Route", 5)
        recorder.reportHosted("network", "wifi", 6)
        recorder.reportHosted("ghost", "x", 7)
        recorder.reportHosted("", "", 8)

        assertEquals(listOf("Route" to 5L), received)
        assertEquals(3, countOf(StateCount.UNDECLARED_UPDATE))
    }

    @Test
    fun `counters saturate at int max`() {
        val network = declare("network")
        report(network, "wifi")
        val journal = openJournal()
        report(network, "wifi", dropped = Int.MAX_VALUE)
        report(network, "wifi", dropped = Int.MAX_VALUE)
        recorder.switchJournal(null, 0)
        assertEquals(Int.MAX_VALUE, checkNotNull(journal.close).tallies.single().reportedDrops)
    }

    @Test
    fun `concurrent reports are totally ordered for all readers`() {
        val threads = 8
        val changesPerThread = 400
        val declarations = List(threads) { declare("state-$it", limit = changesPerThread) }
        val journal = openJournal()
        val seen = ConcurrentLinkedQueue<StateSnapshot>()
        val done = AtomicBoolean(false)
        val reader = thread {
            var last = -1L
            while (!done.get()) {
                val snapshot = recorder.current()
                if (snapshot.sequence != last) {
                    last = snapshot.sequence
                    seen += snapshot
                }
            }
        }
        val barrier = CyclicBarrier(threads)
        val reporters = declarations.mapIndexed { index, declaration ->
            thread {
                barrier.await()
                repeat(changesPerThread) { report(declaration, "$index-$it") }
            }
        }
        reporters.forEach(Thread::join)
        done.set(true)
        reader.join()
        seen += recorder.current()

        // every change has a number of its own, and the journal has them in that order with none missing
        val changes = journal.changes
        assertEquals((1L..threads * changesPerThread).toList(), changes.map { it.sequence })

        // a snapshot numbered N holds exactly what changes 1 to N lead to, so it never mixes two moments
        val valuesAt = HashMap<Long, Map<String, String>>()
        val running = LinkedHashMap<String, String>()
        valuesAt[0L] = emptyMap()
        changes.forEach { change ->
            running[change.name] = change.value
            valuesAt[change.sequence] = LinkedHashMap(running)
        }
        seen.forEach { snapshot ->
            val values = (0 until snapshot.size).associate { snapshot.nameAt(it) to snapshot.valueAt(it) }
            assertEquals(valuesAt[snapshot.sequence], values)
        }
        assertEquals(threads * changesPerThread.toLong(), recorder.current().sequence)
    }

    @Test
    fun `packed text is computed once per snapshot`() {
        val network = declare("network")
        report(network, "wifi")
        val snapshot = recorder.current()
        assertSame(snapshot.packed(), recorder.current().packed())

        report(network, "wan")
        assertEquals("network=wan", recorder.current().packed())
    }

    @Test
    fun `two journals failing in one switch are counted as two stops`() {
        val network = declare("network")
        report(network, "wifi")
        val first = openJournal()
        first.accepting = false
        val second = FakeStateJournal().apply { accepting = false }
        recorder.switchJournal(second, clock.now())

        assertEquals(2, countOf(StateCount.JOURNAL_STOPPED))
    }

    @Test
    fun `journal whose opening cannot be made never starts and is counted as one stop`() {
        var failing = false
        recorder = StateRecorder(clock, telemetry) { if (failing) error("no process identifier") else PROCESS }
        recorder.listenTo(bus)
        val network = declare("network")
        report(network, "wifi", dropped = 2)
        val first = openJournal()
        report(network, "wan")

        failing = true
        val second = FakeStateJournal()
        assertThrows(IllegalStateException::class.java) { recorder.switchJournal(second, clock.now()) }

        // the journal before it was closed with its counts all the same
        assertEquals(2, checkNotNull(first.close).tallies.single().reportedDrops)
        assertEquals(1, countOf(StateCount.JOURNAL_STOPPED))
        // and the one that failed to open is handed nothing, then or later
        report(network, "none")
        recorder.switchJournal(null, 0)
        assertTrue(second.records.isEmpty())
        assertEquals(1, countOf(StateCount.JOURNAL_STOPPED))
        assertEquals("none", recorder.current().valueAt(0))
    }

    @Test
    fun `journal that fails to open takes the pending out-of-session counts with it`() {
        var failing = false
        recorder = StateRecorder(clock, telemetry) { if (failing) error("no process identifier") else PROCESS }
        recorder.listenTo(bus)
        val network = declare("network")
        report(network, "wifi")
        report(network, "wan")

        failing = true
        assertThrows(IllegalStateException::class.java) { recorder.switchJournal(FakeStateJournal(), clock.now()) }
        failing = false
        recorder.switchJournal(null, 0)
        report(network, "none")

        // the two changes counted before the failed opening are not carried to the journal that opens next
        assertEquals(listOf(StateChangeCount("network", 1)), checkNotNull(openJournal().opening).notInSessionCounts)
    }

    @Test
    fun `close that throws stops both journals, counting each once, and lets the first one's counts go`() {
        val network = declare("network")
        val first = FakeStateJournal()
        recorder.switchJournal(ThrowingOnCloseJournal(first), clock.now())
        report(network, "wifi", dropped = 2)
        val second = FakeStateJournal()

        assertThrows(IllegalStateException::class.java) { recorder.switchJournal(second, clock.now()) }

        // the first journal has no close, and the second was not opened: one stop each
        assertNull(first.close)
        assertTrue(second.records.isEmpty())
        assertEquals(2, countOf(StateCount.JOURNAL_STOPPED))

        // the second takes nothing afterwards either, and nothing more is counted for it
        report(network, "wan")
        recorder.switchJournal(null, 0)
        assertTrue(second.records.isEmpty())
        assertEquals(2, countOf(StateCount.JOURNAL_STOPPED))
        // what the first journal had counted went with it: the journal after those two starts from nothing
        val third = openJournal()
        report(network, "none")
        recorder.switchJournal(null, 0)
        assertTrue(checkNotNull(third.close).tallies.isEmpty())
    }

    @Test
    fun `close that throws with no journal to follow counts one stop`() {
        val network = declare("network")
        val only = FakeStateJournal()
        recorder.switchJournal(ThrowingOnCloseJournal(only), clock.now())
        report(network, "wifi")

        assertThrows(IllegalStateException::class.java) { recorder.switchJournal(null, 0) }

        assertNull(only.close)
        assertEquals(1, countOf(StateCount.JOURNAL_STOPPED))
        // nothing is open any more, so the next change counts as made outside a part
        report(network, "wan")
        assertEquals(listOf(StateChangeCount("network", 1)), checkNotNull(openJournal().opening).notInSessionCounts)
    }

    @Test
    fun `blank attribute key on a change is dropped even where its cut form is a declared key`() {
        val cutBlank = " ".repeat(StateLimits.MAX_ATTRIBUTE_KEY_LENGTH - 3) + "..."
        val screen = declare("screen-automatic", keys = listOf(cutBlank))
        val journal = openJournal()
        report(screen, "Home")
        val attributes = linkedMapOf(
            // nothing but white space, and long enough that cutting it gives the declared key
            " ".repeat(StateLimits.MAX_ATTRIBUTE_KEY_LENGTH + 1) to "from-the-blank-key",
            cutBlank to "from-the-declared-key",
        )
        report(screen, "Cart", attributes = attributes)

        assertEquals(listOf(cutBlank, "from-the-declared-key"), journal.changes.last().attributes)
    }

    private fun declare(name: String, limit: Int = StateLimits.DEFAULT_CHANGE_LIMIT, keys: List<String> = emptyList()): StateDeclaration =
        StateDeclaration(name, limit, keys, null).also { bus.emit(StateDeclaration.KEY, it) }

    private fun report(
        declaration: StateDeclaration,
        value: String,
        generated: Boolean = false,
        time: Long = clock.now(),
        attributes: Map<String, String> = emptyMap(),
        dropped: Int = 0,
    ) = bus.emit(StateUpdate.KEY, StateUpdate(declaration, value, generated, time, attributes, dropped))

    private fun openJournal(partStartTimeMs: Long = clock.now()): FakeStateJournal =
        FakeStateJournal().also { recorder.switchJournal(it, partStartTimeMs) }

    private fun countOf(count: StateCount): Int = telemetry.appliedLimits.count { it.first == count.telemetryName }

    /**
     * Takes every record as [delegate] does, but for a close, at which it throws.
     */
    private class ThrowingOnCloseJournal(private val delegate: FakeStateJournal) : StateJournal by delegate {
        override fun handOver(record: StateJournalRecord, settlement: StateRecordSettlement?): Boolean {
            check(record !is StateJournalRecord.Close) { "close cannot be handed over" }
            return delegate.handOver(record, settlement)
        }
    }

    private companion object {
        const val PROCESS = "process-1"
    }
}
