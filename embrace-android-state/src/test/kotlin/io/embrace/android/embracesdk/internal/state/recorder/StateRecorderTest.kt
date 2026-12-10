package io.embrace.android.embracesdk.internal.state.recorder

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.fakes.ConcurrentTelemetryService
import io.embrace.android.embracesdk.internal.state.fakes.FakeStateJournal
import io.embrace.android.embracesdk.internal.state.fakes.FakeStateReplay
import io.embrace.android.embracesdk.internal.state.journal.StateCountEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateTally
import io.embrace.android.embracesdk.internal.state.model.StateDeclaration
import io.embrace.android.embracesdk.internal.state.model.StateUpdate
import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class StateRecorderTest {

    private lateinit var clock: FakeClock
    private lateinit var telemetry: ConcurrentTelemetryService
    private lateinit var replay: FakeStateReplay
    private lateinit var recorder: StateRecorder
    private lateinit var network: StateDeclaration
    private lateinit var screen: StateDeclaration

    @Before
    fun setUp() {
        clock = FakeClock(START_MS)
        telemetry = ConcurrentTelemetryService()
        replay = FakeStateReplay()
        recorder = recorder()
        network = declare("network", changeLimit = 3)
        screen = declare("screen", changeLimit = 100, attributeKeys = listOf("frames.dropped", "frames.expected"))
    }

    @Test
    fun `every change of any state takes the next number and repeats take none`() {
        report(network, "wifi")
        report(screen, "Home")
        report(network, "wifi")
        report(network, "none")

        assertEquals(3, recorder.current().sequence)
        assertEquals("none", recorder.current().valueOf("network")?.text)
        assertEquals("Home", recorder.current().valueOf("screen")?.text)
        assertEquals(1, telemetry.count(StateCount.REPEAT))
        assertEquals(1, telemetry.total())
    }

    @Test
    fun `a repeat that brings drops is not counted as a fault and its drops reach the close`() {
        val journal = openJournal()
        report(network, "wifi")
        report(network, "wifi", drops = 4)
        recorder.changeJournal(null, clock.now())

        assertEquals(0, telemetry.total())
        assertEquals(1, journal.changes().size)
        assertEquals(
            listOf(StateTally("network", refusedChanges = 0, reportedDrops = 4, ownLimit = null, finalValue = null, finalSequence = null)),
            journal.close().tallies,
        )
    }

    @Test
    fun `an update naming an undeclared state changes nothing and is counted`() {
        val neverDeclared = StateDeclaration("thermal", 100, emptyList(), hostedReports = null)
        val sameNameOtherSource = StateDeclaration("network", 100, emptyList(), hostedReports = null)
        report(neverDeclared, "hot", drops = 2)
        report(sameNameOtherSource, "wifi")

        assertSame(StateSnapshot.EMPTY, recorder.current())
        assertEquals(2, telemetry.count(StateCount.UNDECLARED_UPDATE))
    }

    @Test
    fun `a name's earliest declaration wins and an ill-formed name is refused`() {
        val second = declare("network", changeLimit = 50)
        val invalid = declare("Not Valid", changeLimit = 50)
        report(second, "wifi")
        report(invalid, "value")

        assertEquals(2, telemetry.count(StateCount.DECLARATION))
        assertEquals(2, telemetry.count(StateCount.UNDECLARED_UPDATE))
        assertSame(StateSnapshot.EMPTY, recorder.current())
    }

    @Test
    fun `a change made outside any part adds to its state's count, and the following journal starts from those values and counts`() {
        report(network, "wifi")
        report(network, "none")
        report(screen, "Home")
        val journal = openJournal(partStartMs = START_MS + 7)

        val opening = journal.opening()
        assertEquals(PROCESS_ID, opening.processIdentifier)
        assertEquals(START_MS + 7, opening.partStartMs)
        assertEquals(3, opening.snapshot.sequence)
        assertEquals("none", opening.snapshot.valueOf("network")?.text)
        assertEquals(
            listOf(StateCountEntry("network", 2), StateCountEntry("screen", 1)),
            opening.notInSessionCounts,
        )
        assertTrue(journal.changes().isEmpty())
        assertTrue(replay.changes.isEmpty())

        recorder.changeJournal(null, clock.now())
        assertTrue(openJournal().opening().notInSessionCounts.isEmpty())
    }

    @Test
    fun `the change record holds seq, reporter timestamp, value and filtered attributes`() {
        val journal = openJournal()
        report(screen, "Home", timestampMs = START_MS - 50)
        report(
            screen,
            "Cart",
            timestampMs = START_MS - 20,
            attributes = mapOf(
                "frames.dropped" to "3",
                "emb.app.state.new_value" to "forged",
                "undeclared" to "x",
                "frames.expected" to "v".repeat(2001),
            ),
        )

        val changes = journal.changes()
        assertEquals(
            StateJournalRecord.Change(1, START_MS - 50, "screen", StateValue.of("Home", generated = false), emptyMap()),
            changes[0],
        )
        assertEquals(2, changes[1].sequence)
        assertEquals(START_MS - 20, changes[1].timestampMs)
        assertEquals(
            mapOf("frames.dropped" to "3", "frames.expected" to "v".repeat(1997) + "..."),
            changes[1].attributes,
        )
    }

    @Test
    fun `when two attribute keys become equal after the cut, the earlier attribute is kept`() {
        val head = "k".repeat(1000)
        val longKeys = declare("long-keys", changeLimit = 10, attributeKeys = listOf(head + "a"))
        val journal = openJournal()
        report(longKeys, "one")
        report(longKeys, "two", attributes = linkedMapOf(head + "x" to "first", head + "y" to "second"))

        assertEquals(mapOf("k".repeat(997) + "..." to "first"), journal.changes()[1].attributes)
    }

    @Test
    fun `past a state's limit changes keep their numbers and values and the journal records the limit once`() {
        val journal = openJournal()
        listOf("a", "b", "c", "d", "e").forEachIndexed { index, value ->
            report(network, value, timestampMs = START_MS + index)
        }
        report(screen, "Home")
        recorder.changeJournal(null, clock.now())

        assertEquals(listOf(1L, 2L, 3L, 6L), journal.changes().map { it.sequence })
        assertEquals(listOf(StateJournalRecord.Limit("network", 3, 4, START_MS + 3)), journal.limits())
        assertTrue(journal.records.indexOf(journal.limits().single()) < journal.records.indexOf(journal.changes().last()))
        assertEquals("e", recorder.current().valueOf("network")?.text)
        assertEquals(
            StateJournalRecord.Close(
                lastSequence = 6,
                refusedChanges = 2,
                globalLimit = null,
                tallies = listOf(
                    StateTally("network", 2, 0, ownLimit = 3, finalValue = StateValue.of("e", generated = false), finalSequence = 5),
                ),
            ),
            journal.close(),
        )
        assertEquals(2, telemetry.count(StateCount.CHANGE_LIMIT))
        assertEquals(listOf(1L, 2L, 3L, 6L), replay.changes.map { it.record.sequence })
    }

    @Test
    fun `per-state listing counters reset at each part and include an initial value given inside the part`() {
        openJournal()
        report(network, "a")
        report(network, "b")
        report(network, "c")
        val second = openJournal()
        report(network, "d")
        report(network, "e")
        report(network, "f")
        report(network, "g")

        assertEquals(listOf(4L, 5L, 6L), second.changes().map { it.sequence })
        assertEquals(1, telemetry.count(StateCount.CHANGE_LIMIT))
    }

    @Test
    fun `the limit across states counts listed changes only and is recorded with no state`() {
        recorder = recorder(globalChangeLimit = 4)
        network = declare("network", changeLimit = 2)
        screen = declare("screen", changeLimit = 100)
        val journal = openJournal()
        report(network, "a")
        report(network, "b")
        report(network, "c")
        report(screen, "1")
        report(screen, "2")
        report(screen, "3", timestampMs = START_MS + 9)
        recorder.changeJournal(null, clock.now())

        assertEquals(listOf(1L, 2L, 4L, 5L), journal.changes().map { it.sequence })
        assertEquals(
            listOf(
                StateJournalRecord.Limit("network", 2, 3, START_MS),
                StateJournalRecord.Limit(null, 4, 6, START_MS + 9),
            ),
            journal.limits(),
        )
        val close = journal.close()
        assertEquals(2, close.refusedChanges)
        assertEquals(4, close.globalLimit)
        assertEquals(
            listOf(
                StateTally("network", 1, 0, ownLimit = 2, finalValue = StateValue.of("c", generated = false), finalSequence = 3),
                StateTally("screen", 1, 0, ownLimit = null, finalValue = StateValue.of("3", generated = false), finalSequence = 6),
            ),
            close.tallies,
        )
        assertEquals(1, telemetry.count(StateCount.CHANGE_LIMIT))
        assertEquals(1, telemetry.count(StateCount.GLOBAL_CHANGE_LIMIT))
    }

    @Test
    fun `one call closes a part's journal and opens the next and the numbers chain across parts`() {
        val first = openJournal()
        report(network, "a")
        report(screen, "Home")
        val second = openJournal()
        report(screen, "Cart")
        recorder.changeJournal(null, clock.now())
        report(network, "b")
        report(network, "c")
        val third = openJournal()

        assertEquals(2, first.close().lastSequence)
        assertEquals(2, second.opening().snapshot.sequence)
        assertEquals(3, second.close().lastSequence)
        assertEquals(5, third.opening().snapshot.sequence)
        assertEquals(listOf(StateCountEntry("network", 2)), third.opening().notInSessionCounts)
    }

    @Test
    fun `a part begun while no state has a value yet starts at zero with no values and no part start event`() {
        val journal = openJournal()
        report(network, "unknown")

        val opening = journal.opening()
        assertEquals(0, opening.snapshot.sequence)
        assertTrue(opening.snapshot.isEmpty())
        assertTrue(replay.partStarts.isEmpty())
        assertEquals(listOf(1L), journal.changes().map { it.sequence })
        assertNull(replay.changes.single().previous)
    }

    @Test
    fun `a part that opens with values tells the replay its start and the opening values`() {
        report(network, "wifi")
        val journal = openJournal(partStartMs = START_MS + 3)

        val partStart = replay.partStarts.single()
        assertEquals(START_MS + 3, partStart.partStartMs)
        assertSame(journal.opening().snapshot, partStart.snapshot)
        assertSame(partStart, journal.settlements.first())
    }

    @Test
    fun `a change is told to the replay along with the prior value and waits on its own record`() {
        val journal = openJournal()
        report(network, "wifi")
        report(network, "none")

        val event = replay.changes[1]
        assertEquals("wifi", event.previous?.text)
        assertEquals("none", event.snapshot.valueOf("network")?.text)
        assertSame(event, journal.settlements.last())
    }

    @Test
    fun `a record that cannot be handed over stops the journal once and later changes are counted nowhere`() {
        val journal = openJournal()
        report(network, "a")
        journal.acceptsRecords = false
        report(network, "b")
        report(network, "c")
        report(network, "d")
        report(network, "e")
        journal.acceptsRecords = true
        recorder.changeJournal(null, clock.now())

        assertEquals(1, telemetry.count(StateCount.JOURNAL_STOPPED))
        assertEquals(1, telemetry.total())
        assertEquals(5, recorder.current().sequence)
        assertEquals("e", recorder.current().valueOf("network")?.text)
        assertEquals(2, journal.records.size)
        assertTrue(openJournal().opening().notInSessionCounts.isEmpty())
    }

    @Test
    fun `a journal its writer stopped takes nothing more and the recorder counts no second stop`() {
        val journal = openJournal()
        report(network, "a")
        journal.stopped = true
        report(network, "b")
        recorder.changeJournal(null, clock.now())

        assertEquals(listOf(1L), journal.changes().map { it.sequence })
        assertEquals(2, journal.records.size)
        assertEquals(0, telemetry.total())
        assertEquals(2, recorder.current().sequence)
    }

    @Test
    fun `a clock that throws leaves nothing recorded and the unused number goes to the following change`() {
        val journal = openJournal()
        val failingClock = ThrowingClock(clock)
        recorder = recorder(clock = failingClock)
        network = declare("network", changeLimit = 3)
        val fresh = openJournal()
        failingClock.failure = IllegalStateException("clock")

        assertThrows(IllegalStateException::class.java) { report(network, "wifi", drops = 3) }
        failingClock.failure = null
        report(network, "none")
        recorder.changeJournal(null, clock.now())

        assertEquals(listOf(1L), fresh.changes().map { it.sequence })
        assertEquals("none", fresh.changes().single().value.text)
        assertTrue(fresh.close().tallies.isEmpty())
        assertEquals(0, telemetry.total())
        assertTrue(journal.changes().isEmpty())
    }

    @Test
    fun `a replay throwing when notified about a change leaves the change listed and its event counted as left out`() {
        val journal = openJournal()
        replay.changeFailure = IllegalStateException("replay")

        assertThrows(IllegalStateException::class.java) { report(network, "wifi") }
        replay.changeFailure = null
        report(network, "none")

        assertEquals(listOf(1L, 2L), journal.changes().map { it.sequence })
        assertEquals("none", recorder.current().valueOf("network")?.text)
        assertEquals(1, telemetry.count(StateCount.CHANGE_EVENT))
        assertEquals(1, telemetry.total())
        assertEquals(listOf(2L), replay.changes.map { it.record.sequence })
    }

    @Test
    fun `a change event the replay has no room for is counted as left out`() {
        openJournal()
        replay.takesChanges = false
        report(network, "wifi")

        assertEquals(1, telemetry.count(StateCount.CHANGE_EVENT))
    }

    @Test
    fun `a failure that precedes the hand-over of the close stops both journals and counts each`() {
        var failure: Throwable? = null
        recorder = recorder(processIdentifier = { failure?.let { throw it } ?: PROCESS_ID })
        network = declare("network", changeLimit = 3)
        val ending = openJournal()
        report(network, "a")
        failure = IllegalStateException("provider")
        val starting = FakeStateJournal()

        assertThrows(IllegalStateException::class.java) { recorder.changeJournal(starting, clock.now()) }
        report(network, "b")

        assertEquals(2, telemetry.count(StateCount.JOURNAL_STOPPED))
        assertEquals(2, ending.records.size)
        assertTrue(starting.records.isEmpty())
        assertEquals(2, recorder.current().sequence)

        failure = null
        assertTrue(openJournal().opening().notInSessionCounts.isEmpty())
        assertEquals(2, telemetry.total())
    }

    @Test
    fun `a failure after the opening is handed over stops that journal with no further record`() {
        report(network, "a")
        val ending = openJournal()
        replay.partStartFailure = IllegalStateException("replay")
        val starting = FakeStateJournal()

        assertThrows(IllegalStateException::class.java) { recorder.changeJournal(starting, clock.now()) }
        report(network, "b")
        replay.partStartFailure = null
        recorder.changeJournal(null, clock.now())

        assertTrue(ending.records.last() is StateJournalRecord.Close)
        assertEquals(1, starting.records.size)
        assertEquals(1, telemetry.count(StateCount.JOURNAL_STOPPED))
        assertEquals(1, telemetry.total())
        assertEquals(1, replay.partStarts.size)
    }

    @Test
    fun `when the opening's hand-over fails the journal stays unstarted and that is counted once`() {
        report(network, "a")
        val journal = FakeStateJournal().apply { acceptsRecords = false }
        recorder.changeJournal(journal, clock.now())
        report(network, "b")
        recorder.changeJournal(null, clock.now())

        assertEquals(1, telemetry.count(StateCount.JOURNAL_STOPPED))
        assertEquals(1, telemetry.total())
        assertTrue(replay.partStarts.isEmpty())
        assertTrue(openJournal().opening().notInSessionCounts.isEmpty())
    }

    @Test
    fun `a close whose hand-over fails adds to the count of stops`() {
        val journal = openJournal()
        report(network, "a")
        journal.acceptsRecords = false
        recorder.changeJournal(null, clock.now())

        assertEquals(1, telemetry.count(StateCount.JOURNAL_STOPPED))
        assertEquals(2, journal.records.size)
    }

    @Test
    fun `drops reported between parts are carried into the tally of the part that follows`() {
        report(network, "wifi")
        report(network, "wifi", drops = 3)
        val first = openJournal()
        recorder.changeJournal(null, clock.now())
        report(network, "wifi", drops = 2)
        val second = openJournal()
        recorder.changeJournal(null, clock.now())

        assertEquals(3, first.close().tallies.single().reportedDrops)
        assertEquals(2, second.close().tallies.single().reportedDrops)
        assertEquals(0, telemetry.total())
    }

    @Test
    fun `a journal that cannot start for want of a process id still uses up the between-part counts`() {
        var failure: Throwable? = IllegalStateException("provider")
        recorder = recorder(processIdentifier = { failure?.let { throw it } ?: PROCESS_ID })
        network = declare("network", changeLimit = 3)
        report(network, "a")

        assertThrows(IllegalStateException::class.java) { recorder.changeJournal(FakeStateJournal(), clock.now()) }
        recorder.changeJournal(null, clock.now())
        failure = null

        assertTrue(openJournal().opening().notInSessionCounts.isEmpty())
        assertEquals(1, telemetry.count(StateCount.JOURNAL_STOPPED))
        assertEquals(1, telemetry.total())
    }

    @Test
    fun `a throw while the close is handed over also keeps the following journal from starting`() {
        val ending = openJournal()
        report(network, "a")
        ending.appendFailure = IllegalStateException("journal")
        val starting = FakeStateJournal()

        assertThrows(IllegalStateException::class.java) { recorder.changeJournal(starting, clock.now()) }

        assertTrue(starting.records.isEmpty())
        assertEquals(2, telemetry.count(StateCount.JOURNAL_STOPPED))
        assertEquals(2, telemetry.total())
    }

    @Test
    fun `a change whose record is not taken is never offered to the replay`() {
        val journal = openJournal()
        journal.acceptsRecords = false
        replay.takesChanges = false
        report(network, "wifi")

        assertTrue(replay.changes.isEmpty())
        assertEquals(1, telemetry.count(StateCount.JOURNAL_STOPPED))
        assertEquals(1, telemetry.total())
    }

    @Test
    fun `a count saturates at the 32 bit maximum`() {
        val journal = openJournal()
        report(network, "a", drops = Int.MAX_VALUE)
        report(network, "a", drops = Int.MAX_VALUE)
        recorder.changeJournal(null, clock.now())

        assertEquals(Int.MAX_VALUE, journal.close().tallies.single().reportedDrops)
    }

    @Test
    fun `a hosted report finds its receiver through the accepted declaration only`() {
        var received: String? = null
        val hosted = StateDeclaration("hosted", 10, emptyList()) { text, _ -> received = text }
        recorder.onDeclaration(hosted)
        recorder.onDeclaration(StateDeclaration("hosted", 10, emptyList()) { _, _ -> received = "other" })

        recorder.hostedReceiver("hosted")?.onHostedReport("Home", clock.now())

        assertEquals("Home", received)
        assertNull(recorder.hostedReceiver("network"))
        assertNull(recorder.hostedReceiver("unknown"))
    }

    @Test
    fun `a time is placed among the last 64 snapshots and a tie counts as after the change`() {
        assertSame(StateSnapshot.EMPTY, recorder.at(START_MS - 1_000))
        repeat(3) { index ->
            clock.tick(10)
            report(screen, "screen-$index")
        }
        // two changes recorded in one millisecond
        report(network, "wifi")

        assertEquals(0L, recorder.at(START_MS + 9)?.sequence)
        assertEquals(1L, recorder.at(START_MS + 10)?.sequence)
        assertEquals(2L, recorder.at(START_MS + 29)?.sequence)
        assertEquals(4L, recorder.at(START_MS + 30)?.sequence)
        assertEquals(4L, recorder.at(START_MS + 1_000)?.sequence)

        repeat(60) { index ->
            clock.tick(10)
            report(screen, "later-$index")
        }
        assertEquals(64, recorder.current().sequence)
        assertNull(recorder.at(START_MS + 9))
        assertEquals(1L, recorder.at(START_MS + 10)?.sequence)
        clock.tick(10)
        report(screen, "last")
        assertNull(recorder.at(START_MS + 10))
        assertEquals(2L, recorder.at(START_MS + 20)?.sequence)
    }

    @Test
    fun `changes reported from several threads each take their own number and the journal lists them in that order`() {
        val threads = 8
        val changesPerThread = 400
        val declarations = (0 until threads).map { declare("state-$it", changeLimit = changesPerThread) }
        recorder = recorder(globalChangeLimit = threads * changesPerThread)
        declarations.forEach(recorder::onDeclaration)
        val journal = openJournal()
        val inconsistent = java.util.concurrent.atomic.AtomicInteger()
        val running = java.util.concurrent.atomic.AtomicBoolean(true)

        // every value is the count of its state's changes so far, so a snapshot's values must add up to its number
        val reader = Thread {
            while (running.get()) {
                val snapshot = recorder.current()
                var sum = 0L
                for (index in 0 until snapshot.size) {
                    sum += snapshot.valueAt(index).text.toLong()
                }
                if (sum != snapshot.sequence) {
                    inconsistent.incrementAndGet()
                }
            }
        }.apply { start() }
        val start = java.util.concurrent.CountDownLatch(1)
        val reporters = declarations.map { declaration ->
            Thread {
                start.await()
                for (count in 1..changesPerThread) {
                    report(declaration, count.toString())
                }
            }.apply { start() }
        }
        start.countDown()
        reporters.forEach(Thread::join)
        running.set(false)
        reader.join()

        val listed = journal.changes().map { it.sequence }
        assertEquals((1L..threads * changesPerThread).toList(), listed)
        assertEquals(0, inconsistent.get())
        assertEquals(0, telemetry.total())
        declarations.forEach { declaration ->
            val ownValues = journal.changes().filter { it.name == declaration.name }.map { it.value.text.toInt() }
            assertEquals((1..changesPerThread).toList(), ownValues)
        }
    }

    private fun recorder(
        clock: Clock = this.clock,
        processIdentifier: () -> String = { PROCESS_ID },
        globalChangeLimit: Int = 10_000,
    ) = StateRecorder(clock, processIdentifier, telemetry, replay, globalChangeLimit)

    private fun declare(name: String, changeLimit: Int, attributeKeys: List<String> = emptyList()): StateDeclaration =
        StateDeclaration(name, changeLimit, attributeKeys, hostedReports = null).also(recorder::onDeclaration)

    private fun openJournal(partStartMs: Long = START_MS): FakeStateJournal =
        FakeStateJournal().also { recorder.changeJournal(it, partStartMs) }

    private fun report(
        declaration: StateDeclaration,
        value: String,
        timestampMs: Long = START_MS,
        attributes: Map<String, String> = emptyMap(),
        drops: Int = 0,
    ) {
        recorder.onUpdate(StateUpdate(declaration, StateValue.of(value, generated = false), timestampMs, attributes, drops))
    }

    private class ThrowingClock(private val delegate: Clock) : Clock {
        var failure: RuntimeException? = null

        override fun now(): Long {
            failure?.let { throw it }
            return delegate.now()
        }
    }

    private companion object {
        const val START_MS = 1_700_000_000_000L
        const val PROCESS_ID = "0123456789abcdef"
    }
}
