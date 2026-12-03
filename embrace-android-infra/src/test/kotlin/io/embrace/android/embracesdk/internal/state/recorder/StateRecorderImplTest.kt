package io.embrace.android.embracesdk.internal.state.recorder

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.capture.StateDeclaration
import io.embrace.android.embracesdk.internal.state.capture.StateUpdate
import io.embrace.android.embracesdk.internal.state.fakes.FakeStateJournal
import io.embrace.android.embracesdk.internal.state.fakes.FakeStateReplaySink
import io.embrace.android.embracesdk.internal.state.journal.StateJournalEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.replay.StateReplaySink
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class StateRecorderImplTest {

    private lateinit var clock: FakeClock
    private lateinit var telemetry: FakeInternalTelemetryService
    private lateinit var replay: FakeStateReplaySink
    private lateinit var recorder: StateRecorderImpl
    private lateinit var network: StateDeclaration
    private lateinit var screen: StateDeclaration

    @Before
    fun setUp() {
        clock = FakeClock(1_000)
        telemetry = FakeInternalTelemetryService()
        replay = FakeStateReplaySink()
        recorder = StateRecorderImpl(clock, telemetry, replay, { PROCESS_IDENTIFIER })
        network = StateDeclaration("network", 100, emptyList())
        screen = StateDeclaration("screen-automatic", 1000, listOf("smoothness.dropped_frames", "smoothness.expected_frames"))
        recorder.onDeclaration(network)
        recorder.onDeclaration(screen)
    }

    @Test
    fun `changes are numbered from one and a repeat takes no number and is counted by the guard`() {
        report(network, "unknown")
        report(network, "wifi")
        report(network, "wifi")
        report(network, "none")

        assertEquals(3L, recorder.currentSnapshot().seq)
        assertEquals(listOf(StateEntry("network", "none", false)), recorder.currentSnapshot().entries)
        assertEquals(listOf("state_repeat" to AppliedLimitType.DROP), telemetry.appliedLimits)
    }

    @Test
    fun `a value that differs only in whether the sdk generated it is a change`() {
        report(screen, "Initializing", generated = true)
        report(screen, "Initializing", generated = false)

        assertEquals(2L, recorder.currentSnapshot().seq)
        assertEquals(emptyList<Any>(), telemetry.appliedLimits)
    }

    @Test
    fun `an update for an undeclared name or from another declaration of a taken name is discarded and counted`() {
        report(StateDeclaration("power", 100, emptyList()), "low")
        report(StateDeclaration("network", 100, emptyList()), "wifi")

        assertSame(StateSnapshot.EMPTY, recorder.currentSnapshot())
        assertEquals(List(2) { "state_undeclared_update" to AppliedLimitType.DROP }, telemetry.appliedLimits)
    }

    @Test
    fun `a name declared twice keeps its first declaration, and invalid names are rejected`() {
        val second = StateDeclaration("network", 5, emptyList())
        recorder.onDeclaration(second)
        recorder.onDeclaration(network)
        listOf("", "Network", "net_work", "a".repeat(101), "net.work").forEach {
            recorder.onDeclaration(StateDeclaration(it, 100, emptyList()))
        }
        recorder.onDeclaration(StateDeclaration("a".repeat(100), 100, emptyList()))

        assertSame(network, recorder.declaration("network"))
        assertNull(recorder.declaration("Network"))
        assertEquals(List(6) { "state_declaration" to AppliedLimitType.DROP }, telemetry.appliedLimits)
        report(second, "wifi")
        assertSame(StateSnapshot.EMPTY, recorder.currentSnapshot())
    }

    @Test
    fun `a declaration keeps seven distinct keys that are not reserved and a limit of at least zero`() {
        val longKey = "k".repeat(1_200)
        val declaration = StateDeclaration(
            name = "test",
            limit = -4,
            keys = listOf(
                "emb.app.state", "emb.app.state.", "emb.app.state.x", "emb.state", "emb.state.", "emb.state.y",
                "a", longKey, longKey + "different", "a", "b", "c", "d", "e", "f", "g",
            ),
        )

        assertEquals(0, declaration.limit)
        assertEquals(listOf("a", "k".repeat(997) + "...", "b", "c", "d", "e", "f"), declaration.keys)
    }

    @Test
    fun `a snapshot lists states in the order they were first reported with both written forms`() {
        report(screen, "Initializing", generated = true)
        report(network, "a;b=c~d\\e")
        report(screen, "Home")

        val snapshot = recorder.currentSnapshot()
        assertEquals(listOf("screen-automatic", "network"), snapshot.entries.map { it.name })
        assertEquals("screen-automatic=Home;network=a\\;b\\=c\\~d\\\\e", snapshot.packed)
        report(screen, "Backgrounded", generated = true)
        val next = recorder.currentSnapshot()
        assertEquals("screen-automatic~Backgrounded;network=a\\;b\\=c\\~d\\\\e", next.packed)
        assertEquals(
            listOf(
                "emb.app.state.value_type.screen-automatic" to "system",
                "emb.app.state.value.screen-automatic" to "Backgrounded",
                "emb.app.state.value.network" to "a;b=c~d\\e",
            ),
            next.plain,
        )
        assertEquals("screen-automatic=Home;network=a\\;b\\=c\\~d\\\\e", snapshot.packed)
    }

    @Test
    fun `a time is placed by the moment each snapshot was recorded with a tie counting as after`() {
        assertSame(StateSnapshot.EMPTY, recorder.snapshotAt(0))
        clock.setCurrentTime(2_000)
        report(network, "unknown", timeMs = 1_500)
        report(network, "wifi")
        clock.setCurrentTime(3_000)
        report(network, "none")

        assertEquals(0L, recorder.snapshotAt(1_999)?.seq)
        assertEquals(2L, recorder.snapshotAt(2_000)?.seq)
        assertEquals(2L, recorder.snapshotAt(2_999)?.seq)
        assertEquals(3L, recorder.snapshotAt(3_000)?.seq)
        assertEquals(3L, recorder.snapshotAt(9_000)?.seq)
    }

    @Test
    fun `a timestamp that has fallen out of the retained window has no snapshot`() {
        repeat(StateRecorderImpl.WINDOW_SIZE) {
            clock.tick(10)
            report(network, "value-$it")
        }
        assertNull(recorder.snapshotAt(clock.now() - 10 * StateRecorderImpl.WINDOW_SIZE))
        assertEquals(1L, recorder.snapshotAt(clock.now() - 10 * (StateRecorderImpl.WINDOW_SIZE - 1))?.seq)
        clock.tick(10)
        report(network, "one more")
        assertNull(recorder.snapshotAt(clock.now() - 10 * StateRecorderImpl.WINDOW_SIZE))
        assertEquals(2L, recorder.snapshotAt(clock.now() - 10 * (StateRecorderImpl.WINDOW_SIZE - 1))?.seq)
    }

    @Test
    fun `a change reported while no journal is open updates the values and is tallied when the next journal opens`() {
        val first = FakeStateJournal()
        report(network, "unknown")
        recorder.switchJournal(first, 1_000)
        report(network, "wifi")
        recorder.switchJournal(null, 2_000)
        report(network, "none")
        report(screen, "Home")
        report(network, "wifi")
        val second = FakeStateJournal()
        recorder.switchJournal(second, 3_000)

        val close = first.recordsOf<StateJournalRecord.Close>().single()
        val opening = second.recordsOf<StateJournalRecord.Opening>().single()
        assertEquals(2L, close.lastSeq)
        assertEquals(5L, opening.seq)
        assertEquals(close.lastSeq + opening.notInSessionCounts.values.sum(), opening.seq)
        assertEquals(mapOf("network" to 2, "screen-automatic" to 1), opening.notInSessionCounts)
        assertEquals(listOf(StateEntry("network", "wifi", false), StateEntry("screen-automatic", "Home", false)), opening.entries)
        assertEquals(3_000L, opening.startTimeMs)
        assertEquals(1, replay.changes.size)
    }

    @Test
    fun `a journal that opens while every state is still unset starts at sequence zero with no entries`() {
        val journal = FakeStateJournal()
        recorder.switchJournal(journal, 500)
        report(network, "unknown")

        val opening = journal.records.first() as StateJournalRecord.Opening
        assertEquals(0L, opening.seq)
        assertEquals(emptyList<StateEntry>(), opening.entries)
        assertEquals(1L, journal.recordsOf<StateJournalRecord.Change>().single().seq)
        assertSame(StateSnapshot.EMPTY, replay.openings.single().second)
    }

    @Test
    fun `one call closes a journal and opens the next so the numbers chain`() {
        val first = FakeStateJournal()
        val second = FakeStateJournal()
        recorder.switchJournal(first, 1_000)
        report(network, "unknown")
        report(network, "wifi")
        recorder.switchJournal(second, 2_000)

        assertEquals(2L, first.recordsOf<StateJournalRecord.Close>().single().lastSeq)
        assertEquals(2L, second.recordsOf<StateJournalRecord.Opening>().single().seq)
        assertEquals(emptyMap<String, Int>(), second.recordsOf<StateJournalRecord.Opening>().single().notInSessionCounts)
    }

    @Test
    fun `past its own limit a change keeps its number and value and is counted at the close`() {
        val limited = StateDeclaration("limited", 2, emptyList())
        recorder.onDeclaration(limited)
        val journal = FakeStateJournal()
        recorder.switchJournal(journal, 1_000)
        report(limited, "a", timeMs = 900)
        report(limited, "b", timeMs = 901)
        report(network, "unknown")
        report(limited, "c", timeMs = 903)
        report(network, "wifi")
        report(limited, "d", timeMs = 905)
        recorder.switchJournal(null, 2_000)

        assertEquals(6L, recorder.currentSnapshot().seq)
        assertEquals("d", recorder.currentSnapshot().entry("limited")?.value)
        val kinds = journal.records.map { it::class.simpleName }
        assertEquals(listOf("Opening", "Change", "Change", "Change", "Limit", "Change", "Close"), kinds)
        val limit = journal.recordsOf<StateJournalRecord.Limit>().single()
        assertEquals("limited", limit.stateName)
        assertEquals(2, limit.limit)
        assertEquals(4L, limit.seq)
        assertEquals(903L, limit.timeMs)
        val close = journal.recordsOf<StateJournalRecord.Close>().single()
        assertEquals(2, close.refusedTotal)
        assertNull(close.globalLimit)
        val closed = close.states.single()
        assertEquals("limited", closed.name)
        assertEquals(2, closed.refused)
        assertEquals(2, closed.ownLimit)
        assertEquals(StateEntry("limited", "d", false), closed.finalValue)
        assertEquals(6L, closed.finalSeq)
        assertEquals(List(2) { "state_change_limit" to AppliedLimitType.DROP }, telemetry.appliedLimits)
        assertEquals(listOf(1L, 2L, 3L, 5L), replay.changes.map { it.record.seq })
    }

    @Test
    fun `limits count from nothing in each part`() {
        val limited = StateDeclaration("limited", 1, emptyList())
        recorder.onDeclaration(limited)
        val first = FakeStateJournal()
        recorder.switchJournal(first, 1_000)
        report(limited, "a")
        report(limited, "b")
        val second = FakeStateJournal()
        recorder.switchJournal(second, 2_000)
        report(limited, "c")

        assertEquals(listOf(3L), second.recordsOf<StateJournalRecord.Change>().map { it.seq })
        assertEquals(emptyList<StateJournalRecord.Limit>(), second.recordsOf<StateJournalRecord.Limit>())
    }

    @Test
    fun `the global limit counts listed changes alone and is recorded once`() {
        val wide = StateDeclaration("wide", StateRecorderImpl.GLOBAL_CHANGE_LIMIT + 10, emptyList())
        val narrow = StateDeclaration("narrow", 1, emptyList())
        recorder.onDeclaration(wide)
        recorder.onDeclaration(narrow)
        val journal = FakeStateJournal()
        recorder.switchJournal(journal, 1_000)
        report(narrow, "a")
        report(narrow, "b")
        repeat(StateRecorderImpl.GLOBAL_CHANGE_LIMIT) { report(wide, "value-$it") }
        report(narrow, "c")
        recorder.switchJournal(null, 2_000)

        assertEquals(StateRecorderImpl.GLOBAL_CHANGE_LIMIT, journal.recordsOf<StateJournalRecord.Change>().size)
        val limits = journal.recordsOf<StateJournalRecord.Limit>()
        assertEquals(listOf("narrow", null), limits.map { it.stateName })
        assertEquals(StateRecorderImpl.GLOBAL_CHANGE_LIMIT, limits[1].limit)
        val close = journal.recordsOf<StateJournalRecord.Close>().single()
        assertEquals(StateRecorderImpl.GLOBAL_CHANGE_LIMIT, close.globalLimit)
        assertEquals(3, close.refusedTotal)
        assertEquals(mapOf("narrow" to 2, "wide" to 1), close.states.associate { it.name to it.refused })
        assertNull(close.states.single { it.name == "wide" }.ownLimit)
        assertEquals(2, telemetry.appliedLimits.count { it.first == "state_change_limit" })
        assertEquals(1, telemetry.appliedLimits.count { it.first == "state_global_change_limit" })
    }

    @Test
    fun `drops are counted for their state even on a repeat and wait for the next close with no journal open`() {
        report(network, "unknown", drops = 2)
        report(network, "unknown", drops = 3)
        val journal = FakeStateJournal()
        recorder.switchJournal(journal, 1_000)
        report(network, "unknown", drops = 1)
        recorder.switchJournal(null, 2_000)

        assertEquals(1L, recorder.currentSnapshot().seq)
        val closed = journal.recordsOf<StateJournalRecord.Close>().single().states.single()
        assertEquals(6, closed.drops)
        assertEquals(0, closed.refused)
        assertNull(closed.finalValue)
        assertNull(closed.finalSeq)
        assertEquals(emptyList<Any>(), telemetry.appliedLimits)
    }

    @Test
    fun `counts stop at the largest int`() {
        val journal = FakeStateJournal()
        recorder.switchJournal(journal, 1_000)
        report(network, "unknown", drops = Int.MAX_VALUE)
        report(network, "unknown", drops = 5)
        recorder.switchJournal(null, 2_000)

        assertEquals(Int.MAX_VALUE, journal.recordsOf<StateJournalRecord.Close>().single().states.single().drops)
    }

    @Test
    fun `a change keeps only its declared attributes cut to length with the first of two equal keys`() {
        val journal = FakeStateJournal()
        recorder.switchJournal(journal, 1_000)
        val longKey = "k".repeat(1_200)
        val declaration = StateDeclaration("cut", 100, listOf(longKey, "smoothness.dropped_frames"))
        recorder.onDeclaration(declaration)
        report(
            declaration,
            "a",
            attributes = linkedMapOf(
                longKey + "1" to "first",
                longKey + "2" to "second",
                "smoothness.dropped_frames" to "v".repeat(2_500),
                "other" to "dropped",
                "emb.app.state.new_value" to "dropped",
            ),
        )

        val change = journal.recordsOf<StateJournalRecord.Change>().single()
        assertEquals(
            mapOf("k".repeat(997) + "..." to "first", "smoothness.dropped_frames" to "v".repeat(1_997) + "..."),
            change.attributes,
        )
    }

    @Test
    fun `the replay is told each listed change with the value before it and the snapshot it made`() {
        val journal = FakeStateJournal()
        report(network, "unknown")
        recorder.switchJournal(journal, 1_000)
        report(network, "wifi")
        report(screen, "Home")

        val (opening, openingSnapshot) = replay.openings.single()
        assertEquals(1L, opening.seq)
        assertEquals(1L, openingSnapshot.seq)
        assertEquals(StateEntry("network", "unknown", false), replay.changes[0].previous)
        assertNull(replay.changes[1].previous)
        assertEquals(3L, replay.changes[1].snapshot.seq)
    }

    @Test
    fun `a hand-over that fails stops the journal once and the reporter sees nothing`() {
        listOf(false, true).forEach { throwOnFailure ->
            setUp()
            val journal = FakeStateJournal(failAfter = 2, throwOnFailure = throwOnFailure)
            recorder.switchJournal(journal, 1_000)
            report(network, "unknown")
            report(network, "wifi")
            report(network, "none")
            recorder.switchJournal(null, 2_000)

            assertEquals(3L, recorder.currentSnapshot().seq)
            assertEquals(2, journal.records.size)
            assertEquals(3, journal.attempts)
            assertEquals(listOf("state_journal_stopped" to AppliedLimitType.DROP), telemetry.appliedLimits)
            // the change whose hand-over failed had its event queued, and the journal released it as dropped
            assertEquals(listOf(1L, 2L), replay.changes.map { it.record.seq })
            assertEquals(listOf(true, true, false), replay.settled.map { it.second })
        }
    }

    @Test
    fun `an opening that cannot be handed over is counted as a stop and nothing more is handed over`() {
        val journal = FakeStateJournal(failAfter = 0)
        recorder.switchJournal(journal, 1_000)
        report(network, "unknown")
        recorder.switchJournal(null, 2_000)

        assertEquals(1, journal.attempts)
        assertEquals(listOf("state_journal_stopped" to AppliedLimitType.DROP), telemetry.appliedLimits)
        assertEquals(listOf(false), replay.settled.map { it.second })
    }

    @Test
    fun `a replay that throws never reaches the reporter`() {
        recorder = StateRecorderImpl(clock, telemetry, ThrowingReplaySink(), { PROCESS_IDENTIFIER })
        recorder.onDeclaration(network)
        recorder.switchJournal(FakeStateJournal(), 1_000)
        report(network, "unknown")

        assertEquals(1L, recorder.currentSnapshot().seq)
    }

    @Test
    fun `changes reported from many threads at once each take their own number in one order`() {
        val journal = FakeStateJournal()
        recorder.switchJournal(journal, 1_000)
        val threads = 8
        val perThread = 500
        val declarations = List(threads) { StateDeclaration("state-$it", perThread, emptyList()) }
        declarations.forEach(recorder::onDeclaration)
        val start = java.util.concurrent.CyclicBarrier(threads)
        val workers = declarations.map { declaration ->
            kotlin.concurrent.thread {
                start.await()
                repeat(perThread) { report(declaration, "value-$it") }
            }
        }
        workers.forEach { it.join() }

        val changes = journal.recordsOf<StateJournalRecord.Change>()
        assertEquals((1L..threads * perThread).toList(), changes.map { it.seq })
        val values = LinkedHashMap<String, String>()
        replay.changes.forEach { change ->
            values[change.record.name] = change.record.value
            assertEquals(values.toList(), change.snapshot.entries.map { it.name to it.value })
            assertEquals(change.record.seq, change.snapshot.seq)
        }
        assertTrue(telemetry.appliedLimits.isEmpty())
    }

    @Test
    fun `a change after the part's journal stopped on its worker counts against nothing and makes no event`() {
        val journal = FakeStateJournal()
        recorder.switchJournal(journal, 1_000)
        report(network, "unknown")
        journal.stopOnWorker()
        repeat(150) { report(network, "value-$it") }
        recorder.switchJournal(FakeStateJournal(), 2_000)

        assertEquals(151L, recorder.currentSnapshot().seq)
        assertEquals("value-149", recorder.currentSnapshot().entry("network")?.value)
        assertEquals(listOf(1L), journal.recordsOf<StateJournalRecord.Change>().map { it.seq })
        assertEquals(listOf(1L), replay.changes.map { it.record.seq })
        assertTrue(telemetry.appliedLimits.isEmpty())
        // the part was still running, so none of those changes was made outside a part
        assertEquals(emptyMap<String, Int>(), replay.openings.last().first.notInSessionCounts)
    }

    @Test
    fun `a repeat or an undeclared update is still counted while no journal is open or after the journal stopped`() {
        report(network, "unknown")
        report(network, "unknown")
        report(StateDeclaration("power", 100, emptyList()), "low")
        val journal = FakeStateJournal()
        recorder.switchJournal(journal, 1_000)
        journal.stopOnWorker()
        report(network, "wifi")
        report(network, "wifi")
        report(StateDeclaration("power", 100, emptyList()), "low")

        assertEquals(
            List(2) {
                listOf("state_repeat" to AppliedLimitType.DROP, "state_undeclared_update" to AppliedLimitType.DROP)
            }.flatten(),
            telemetry.appliedLimits,
        )
    }

    @Test
    fun `an opening record carries the identifier of the process that is writing`() {
        val journal = FakeStateJournal()
        recorder.switchJournal(journal, 1_000)

        assertEquals(PROCESS_IDENTIFIER, journal.recordsOf<StateJournalRecord.Opening>().single().processIdentifier)
    }

    @Test
    fun `a reporter does not wait while the process identifier is first worked out`() {
        val inProvider = CountDownLatch(1)
        val releaseProvider = CountDownLatch(1)
        recorder = StateRecorderImpl(clock, telemetry, replay, {
            inProvider.countDown()
            assertTrue(releaseProvider.await(WAIT_SECONDS, TimeUnit.SECONDS))
            PROCESS_IDENTIFIER
        })
        recorder.onDeclaration(network)
        val opener = Thread { recorder.switchJournal(FakeStateJournal(), 1_000) }
        opener.start()
        assertTrue(inProvider.await(WAIT_SECONDS, TimeUnit.SECONDS))

        val reported = CountDownLatch(1)
        Thread {
            report(network, "unknown")
            reported.countDown()
        }.start()
        val reportedWhileHeld = reported.await(WAIT_SECONDS, TimeUnit.SECONDS)
        releaseProvider.countDown()
        opener.join(WAIT_SECONDS * 1_000)

        assertTrue(reportedWhileHeld)
    }

    private fun report(
        declaration: StateDeclaration,
        value: String,
        generated: Boolean = false,
        timeMs: Long = clock.now(),
        attributes: Map<String, String> = emptyMap(),
        drops: Int = 0,
    ) {
        recorder.onUpdate(StateUpdate(declaration, value, generated, timeMs, attributes, drops))
    }

    private class ThrowingReplaySink : StateReplaySink {
        override fun queueSnapshot(opening: StateJournalRecord.Opening, snapshot: StateSnapshot): StateJournalEntry =
            error("replay failed")

        override fun queueChange(change: StateJournalRecord.Change, snapshot: StateSnapshot, previous: StateEntry?): StateJournalEntry =
            error("replay failed")
    }

    private companion object {
        const val PROCESS_IDENTIFIER = "a1b2c3d4e5f60718"
        const val WAIT_SECONDS = 10L
    }
}
