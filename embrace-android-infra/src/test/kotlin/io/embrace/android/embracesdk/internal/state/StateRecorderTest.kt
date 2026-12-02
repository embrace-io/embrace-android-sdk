package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class StateRecorderTest {

    private lateinit var clock: FakeClock
    private lateinit var telemetry: CountingTelemetryService
    private lateinit var recorder: StateRecorder
    private lateinit var replay: RecordingReplay

    private val network = StateDeclaration("network", 100)
    private val power = StateDeclaration("power", 100)
    private val screen = StateDeclaration("screen-automatic", 1000, listOf("frames.dropped", "frames.expected"))

    @Before
    fun setUp() {
        clock = FakeClock(START_MS)
        telemetry = CountingTelemetryService()
        replay = RecordingReplay()
        recorder = StateRecorder(clock, telemetry).also { it.replay = replay }
        listOf(network, power, screen).forEach(recorder::onDeclaration)
    }

    @Test
    fun `sequence increments by one per change and only the changed state's value is replaced`() {
        val journal = openJournal()
        report(network, "wifi")
        report(screen, "Home")
        report(network, "none")

        assertEquals(listOf(1L, 2L, 3L), journal.changes.map { it.sequence })
        assertEquals(listOf("network", "screen-automatic", "network"), journal.changes.map { it.name })
        val now = recorder.current()
        assertEquals(3L, now.sequence)
        assertEquals(mapOf("network" to StateValue.of("none"), "screen-automatic" to StateValue.of("Home")), now.toMap())
        assertEquals("network=none;screen-automatic=Home", now.packed())
    }

    @Test
    fun `a repeated value consumes no sequence number and is counted unless it reports drops`() {
        val journal = openJournal()
        report(network, "wifi")
        report(network, "wifi")
        assertEquals(1L, recorder.current().sequence)
        assertEquals(1, telemetry.count(StateCounts.REPEAT))

        recorder.onUpdate(StateUpdate(network, StateValue.of("wifi"), clock.now(), droppedCount = 4))
        assertEquals(1L, recorder.current().sequence)
        assertEquals(1, telemetry.count(StateCounts.REPEAT))

        // the same text marked as made up by the SDK is another value
        recorder.onUpdate(StateUpdate(network, StateValue.of("wifi", generated = true), clock.now()))
        assertEquals(2L, recorder.current().sequence)

        recorder.endJournal()
        val entry = checkNotNull(journal.close).states.single()
        assertEquals("network", entry.name)
        assertEquals(0, entry.refusedChanges)
        assertEquals(4, entry.reportedDrops)
        assertNull(entry.finalValue)
        assertNull(entry.finalSequence)
        assertEquals(0, checkNotNull(journal.close).refusedChanges)
    }

    @Test
    fun `values equal after truncation are treated as a repeat`() {
        val base = "x".repeat(STATE_VALUE_MAX_LENGTH)
        report(network, base + "a")
        report(network, base + "b")
        assertEquals(1L, recorder.current().sequence)
        val text = checkNotNull(recorder.current().valueOf("network")).text
        assertEquals(STATE_VALUE_MAX_LENGTH, text.length)
        assertTrue(text.endsWith("..."))
    }

    @Test
    fun `updates for an unknown name or from a different declaration instance are ignored and counted`() {
        val journal = openJournal()
        report(StateDeclaration("battery", 100), "low")
        report(StateDeclaration("network", 100), "wifi")

        assertEquals(0L, recorder.current().sequence)
        assertEquals(0, recorder.current().size)
        assertTrue(journal.changes.isEmpty())
        assertTrue(replay.changes.isEmpty())
        assertEquals(2, telemetry.count(StateCounts.UNDECLARED_UPDATE))
    }

    @Test
    fun `a second declaration of a registered name is refused and counted`() {
        val fresh = StateRecorder(clock, telemetry)
        val invalid = listOf("", "Network", "net work", "net.work", "n".repeat(101), "état")
        invalid.forEach { fresh.onDeclaration(StateDeclaration(it, 100)) }
        assertEquals(invalid.size, telemetry.count(StateCounts.DECLARATION_REFUSED))

        val first = StateDeclaration("a-1", 2)
        val second = StateDeclaration("a-1", 50)
        fresh.onDeclaration(first)
        fresh.onDeclaration(second)
        assertEquals(invalid.size + 1, telemetry.count(StateCounts.DECLARATION_REFUSED))

        // the limit in force is the first declaration's, and the second declaration's updates are discarded
        val journal = RecordingJournal()
        fresh.beginJournal(journal, clock.now())
        listOf("1", "2", "3").forEach { fresh.onUpdate(StateUpdate(first, StateValue.of(it), clock.now())) }
        fresh.onUpdate(StateUpdate(second, StateValue.of("4"), clock.now()))
        assertEquals(listOf("1", "2"), journal.changes.map { it.value.text })
        assertEquals("3", checkNotNull(fresh.current().valueOf("a-1")).text)

        assertTrue(StateRecorder.isValidStateName("n".repeat(100)))
        assertTrue(StateRecorder.isValidStateName("screen-automatic-2"))
    }

    @Test
    fun `attributes outside the declared keys are dropped, and only seven declared keys are honoured`() {
        val longKey = "k".repeat(STATE_ATTRIBUTE_KEY_MAX_LENGTH + 20)
        val reserved =
            listOf("emb.app.state.seq", "emb.state.x", "emb.state", "emb.state.", "emb.app.state", "emb.app.state.")
        val declared = reserved + listOf("a", "a", longKey, longKey + "tail") + (1..8).map { "extra$it" }
        val state = StateDeclaration("many", 100, declared)
        recorder.onDeclaration(state)
        val journal = openJournal()
        report(state, "first")

        val supplied = linkedMapOf(
            "emb.app.state.seq" to "1",
            "emb.state.x" to "1",
            "emb.state" to "1",
            "emb.state." to "1",
            "emb.app.state" to "1",
            "emb.app.state." to "1",
            "a" to "v".repeat(STATE_VALUE_MAX_LENGTH + 5),
            longKey + "other-tail" to "long",
            "extra5" to "kept",
            "extra6" to "over the seven keys kept",
            "unknown" to "dropped",
        )
        recorder.onUpdate(StateUpdate(state, StateValue.of("second"), clock.now(), supplied))

        val kept = journal.changes.last().attributes.associate { it.key to it.value }
        val cutKey = limitStateAttributeKey(longKey)
        assertEquals(setOf("a", cutKey, "extra5"), kept.keys)
        assertEquals(STATE_VALUE_MAX_LENGTH, kept.getValue("a").length)
        assertEquals("long", kept[cutKey])
        assertEquals("second", journal.changes.last().value.text)
    }

    @Test
    fun `keep takes the first of two supplied keys that truncate to the same declared key`() {
        val longKey = "k".repeat(STATE_ATTRIBUTE_KEY_MAX_LENGTH + 20)
        val state = StateDeclaration("cut", 100, listOf(longKey + "-as-declared"))
        recorder.onDeclaration(state)
        val journal = openJournal()
        report(state, "first")

        val supplied = linkedMapOf(longKey + "-given-first" to "1", longKey + "-given-second" to "2")
        recorder.onUpdate(StateUpdate(state, StateValue.of("second"), clock.now(), supplied))

        val kept = journal.changes.last().attributes.map { it.key to it.value }
        assertEquals(listOf(limitStateAttributeKey(longKey) to "1"), kept)
    }

    @Test
    fun `past a state's change limit the snapshot still advances and the close record holds the refused count`() {
        val limited = StateDeclaration("limited", 3)
        recorder.onDeclaration(limited)
        val journal = openJournal()
        (1..5).forEach { report(limited, "v$it") }
        report(network, "wifi")
        report(limited, "v6")

        assertEquals(listOf("v1", "v2", "v3"), journal.changes.filter { it.name == "limited" }.map { it.value.text })
        assertEquals(listOf(1L, 2L, 3L, 6L), journal.changes.map { it.sequence })
        val limit = journal.records.filterIsInstance<StateJournalRecord.LimitReached>().single()
        assertEquals("limited", limit.name)
        assertEquals(3, limit.limit)
        assertEquals(4L, limit.sequence)
        assertTrue(journal.records.indexOf(limit) < journal.records.indexOf(journal.changes.last()))
        assertEquals("v6", checkNotNull(recorder.current().valueOf("limited")).text)
        assertEquals(7L, recorder.current().sequence)
        assertEquals(3, telemetry.count(StateCounts.STATE_LIMIT))
        assertEquals(4, replay.changes.size)

        recorder.endJournal()
        val close = checkNotNull(journal.close)
        assertEquals(7L, close.lastSequence)
        assertEquals(3, close.refusedChanges)
        assertNull(close.globalLimit)
        val entry = close.states.single()
        assertEquals(3, entry.refusedChanges)
        assertEquals(3, entry.limit)
        assertEquals(StateValue.of("v6"), entry.finalValue)
        assertEquals(7L, entry.finalSequence)
    }

    @Test
    fun `the global limit counts listed changes and emits a single limit record`() {
        val small = StateRecorder(clock, telemetry, globalChangeLimit = 4)
        val a = StateDeclaration("a", 2)
        val b = StateDeclaration("b", 100)
        listOf(a, b).forEach(small::onDeclaration)
        val journal = RecordingJournal()
        small.beginJournal(journal, clock.now())
        fun set(
            state: StateDeclaration,
            value: String,
        ) = small.onUpdate(StateUpdate(state, StateValue.of(value), clock.now()))

        listOf("1", "2", "3").forEach { set(a, it) }
        listOf("1", "2", "3", "4").forEach { set(b, it) }

        // a's third change was refused by its own limit and takes no place under the limit across states
        assertEquals(listOf(1L, 2L, 4L, 5L), journal.changes.map { it.sequence })
        val limits = journal.records.filterIsInstance<StateJournalRecord.LimitReached>()
        assertEquals(listOf("a", null), limits.map { it.name })
        assertEquals(listOf(2, 4), limits.map { it.limit })
        assertEquals(listOf(3L, 6L), limits.map { it.sequence })
        assertEquals(2, telemetry.count(StateCounts.GLOBAL_LIMIT))
        assertEquals("4", checkNotNull(small.current().valueOf("b")).text)

        small.endJournal()
        val close = checkNotNull(journal.close)
        assertEquals(4, close.globalLimit)
        assertEquals(3, close.refusedChanges)
        val entries = close.states.associateBy { it.name }
        assertEquals(1, entries.getValue("a").refusedChanges)
        assertEquals(2, entries.getValue("a").limit)
        assertEquals(2, entries.getValue("b").refusedChanges)
        assertNull(entries.getValue("b").limit)
        assertEquals(StateValue.of("4"), entries.getValue("b").finalValue)
        assertEquals(7L, entries.getValue("b").finalSequence)
    }

    @Test
    fun `trackAppliedLimit is called while an onUpdate from another thread can still complete`() {
        var updatedWhileCounting = false
        lateinit var counted: StateRecorder
        val countingTelemetry = object : InternalTelemetryService by CountingTelemetryService() {
            override fun trackAppliedLimit(telemetryType: String, limitType: AppliedLimitType) {
                // an update from another thread would wait for the recorder's lock if this were called with it held
                val other = thread { counted.onUpdate(StateUpdate(power, StateValue.of("low"), clock.now())) }
                other.join(TimeUnit.SECONDS.toMillis(5))
                updatedWhileCounting = !other.isAlive
            }
        }
        counted = StateRecorder(clock, countingTelemetry)
        listOf(network, power).forEach(counted::onDeclaration)
        counted.onUpdate(StateUpdate(network, StateValue.of("wifi"), clock.now()))

        // a repeated value is counted, and nothing else here is
        counted.onUpdate(StateUpdate(network, StateValue.of("wifi"), clock.now()))
        assertTrue(updatedWhileCounting)
        assertEquals(StateValue.of("low"), counted.current().toMap()["power"])
    }

    @Test
    fun `updates without a journal increment a per-state tally that the next open record carries`() {
        val first = openJournal()
        report(network, "wifi")
        recorder.endJournal()
        assertEquals(1L, checkNotNull(first.close).lastSequence)

        report(network, "none")
        report(network, "wifi")
        report(screen, "Home")
        recorder.onUpdate(StateUpdate(power, StateValue.of("unknown"), clock.now(), droppedCount = 2))
        assertTrue(replay.changes.size == 1)

        val second = openJournal()
        assertEquals(5L, second.open.sequence)
        assertEquals(
            mapOf("network" to 2, "screen-automatic" to 1, "power" to 1),
            second.open.notInSessionCounts.associate { it.name to it.count },
        )
        assertEquals("wifi", checkNotNull(second.open.snapshot.valueOf("network")).text)
        assertTrue(second.changes.isEmpty())

        // second.open.sequence == first.close.lastSequence + sum(notInSessionCounts)
        assertEquals(
            second.open.sequence,
            checkNotNull(first.close).lastSequence + second.open.notInSessionCounts.sumOf {
                it.count
            },
        )

        // the dropped count reported while no journal was open is in the next close record
        recorder.endJournal()
        assertEquals(2, checkNotNull(second.close).states.single { it.name == "power" }.reportedDrops)

        val third = openJournal()
        assertTrue(third.open.notInSessionCounts.isEmpty())
        recorder.endJournal()
        assertTrue(checkNotNull(third.close).states.isEmpty())
    }

    @Test
    fun `beginJournal closes the current journal before opening the next`() {
        val first = openJournal()
        report(network, "wifi")
        val second = openJournal()
        report(network, "none")

        assertEquals(1L, checkNotNull(first.close).lastSequence)
        assertEquals(listOf(1L), first.changes.map { it.sequence })
        assertEquals(1L, second.open.sequence)
        assertTrue(second.open.notInSessionCounts.isEmpty())
        assertEquals(listOf(2L), second.changes.map { it.sequence })
        assertEquals(listOf(first.open, second.open), replay.opened)
    }

    @Test
    fun `a throwing or refusing journal never surfaces to onUpdate and gets no further records`() {
        val throwing =
            RecordingJournal { record -> if (record is StateJournalRecord.Change) error("worker failed") else true }
        recorder.beginJournal(throwing, clock.now())
        report(network, "wifi")
        report(network, "none")
        assertEquals(1, telemetry.count(StateCounts.JOURNAL_STOPPED))
        assertEquals("none", checkNotNull(recorder.current().valueOf("network")).text)
        assertEquals(2L, recorder.current().sequence)
        assertTrue(replay.changes.isEmpty())

        // nothing more is handed to a stopped journal, not even the end of its part, and its counts go with it
        recorder.endJournal()
        assertEquals(1, throwing.records.size)

        val refusing = RecordingJournal { false }
        recorder.beginJournal(refusing, clock.now())
        assertEquals(2, telemetry.count(StateCounts.JOURNAL_STOPPED))
        assertEquals(1, replay.opened.size)
        report(network, "wifi")
        val next = openJournal()
        assertTrue(next.open.notInSessionCounts.isEmpty())
        assertEquals(3L, next.open.sequence)
    }

    @Test
    fun `a Change settled as written whose offer returns false is replayed and counts one stop`() {
        val journal = LateFailingJournal { it is StateJournalRecord.Change }
        recorder.beginJournal(journal, clock.now())
        report(network, "wifi")

        assertEquals(listOf(1L), replay.changes.map { it.first.sequence })
        assertEquals(1, telemetry.count(StateCounts.JOURNAL_STOPPED))
        assertEquals(0, telemetry.count(StateCounts.EVENT_LEFT_OUT))

        // the journal has stopped all the same: nothing after that change is handed over or replayed
        report(network, "none")
        recorder.endJournal()
        assertEquals(2, journal.records.size)
        assertEquals(1, replay.changes.size)
        assertEquals(1, telemetry.count(StateCounts.JOURNAL_STOPPED))
        assertEquals(0, telemetry.count(StateCounts.EVENT_LEFT_OUT))
    }

    @Test
    fun `an Open settled as written whose offer returns false is replayed and counts one stop`() {
        val journal = LateFailingJournal { it is StateJournalRecord.Open }
        recorder.beginJournal(journal, clock.now())

        assertEquals(1, replay.opened.size)
        assertEquals(1, telemetry.count(StateCounts.JOURNAL_STOPPED))

        report(network, "wifi")
        recorder.endJournal()
        assertEquals(1, journal.records.size)
        assertTrue(replay.changes.isEmpty())
        assertEquals(1, telemetry.count(StateCounts.JOURNAL_STOPPED))
    }

    @Test
    fun `a Change settled as written whose offer returns false counts state_change_event when the replay is full`() {
        val journal = LateFailingJournal { it is StateJournalRecord.Change }
        recorder.beginJournal(journal, clock.now())
        replay.full = true
        report(network, "wifi")

        assertEquals(1, telemetry.count(StateCounts.JOURNAL_STOPPED))
        assertEquals(1, telemetry.count(StateCounts.EVENT_LEFT_OUT))
    }

    @Test
    fun `onJournalStopped ends listing for the current journal and counts once`() {
        val journal = openJournal()
        report(network, "wifi")
        recorder.onJournalStopped(journal)
        recorder.onJournalStopped(journal)
        report(network, "none")
        recorder.endJournal()

        assertEquals(1, telemetry.count(StateCounts.JOURNAL_STOPPED))
        assertEquals(listOf(1L), journal.changes.map { it.sequence })
        assertNull(journal.close)
        assertEquals(2L, recorder.current().sequence)
    }

    @Test
    fun `a change record keeps the reported timestamp even when it is lower than the previous one`() {
        val journal = openJournal()
        clock.tick(500)
        recorder.onUpdate(StateUpdate(network, StateValue.of("wifi"), START_MS + 400))
        recorder.onUpdate(StateUpdate(screen, StateValue.of("Home"), START_MS + 100))

        assertEquals(listOf(START_MS + 400, START_MS + 100), journal.changes.map { it.timestampMs })
        assertEquals(listOf(1L, 2L), journal.changes.map { it.sequence })
        assertEquals(START_MS + 500, recorder.current().recordedAtMs)
    }

    @Test
    fun `snapshotAt returns the latest snapshot at or before a time, or null beyond the window`() {
        assertSame(StateSnapshot.EMPTY, recorder.snapshotAt(START_MS - 1000))

        report(network, "wifi")
        clock.tick(10)
        report(network, "none")
        report(screen, "Home")
        clock.tick(10)
        report(network, "wifi")

        assertEquals(0L, checkNotNull(recorder.snapshotAt(START_MS - 1)).sequence)
        assertEquals(1L, checkNotNull(recorder.snapshotAt(START_MS)).sequence)
        assertEquals(1L, checkNotNull(recorder.snapshotAt(START_MS + 9)).sequence)

        // three changes share START_MS + 10: the lookup resolves to the highest sequence at that timestamp
        assertEquals(3L, checkNotNull(recorder.snapshotAt(START_MS + 10)).sequence)
        assertEquals(4L, checkNotNull(recorder.snapshotAt(START_MS + 20)).sequence)
        assertEquals(4L, checkNotNull(recorder.snapshotAt(START_MS + 5000)).sequence)

        repeat(StateRecorder.WINDOW_SIZE - 5) {
            clock.tick(10)
            report(network, "v$it")
        }
        // 63 changes so far: the history still reaches back to before the first
        assertEquals(0L, checkNotNull(recorder.snapshotAt(START_MS - 1)).sequence)
        clock.tick(10)
        report(network, "one more")
        assertEquals(64L, recorder.current().sequence)
        assertNull(recorder.snapshotAt(START_MS - 1))
        assertEquals(1L, checkNotNull(recorder.snapshotAt(START_MS + 9)).sequence)
        clock.tick(10)
        report(network, "and another")
        assertNull(recorder.snapshotAt(START_MS + 9))
        assertEquals(3L, checkNotNull(recorder.snapshotAt(START_MS + 10)).sequence)
    }

    @Test
    fun `a replay that rejects a change is counted and the change is still journaled`() {
        val journal = openJournal()
        replay.full = true
        report(network, "wifi")
        assertEquals(1, journal.changes.size)
        assertEquals(1, telemetry.count(StateCounts.EVENT_LEFT_OUT))
    }

    @Test
    fun `reportHosted calls the handler registered in the state's declaration`() {
        val received = mutableListOf<Pair<String, Long>>()
        val hosted = StateDeclaration("hosted", 100, hostedReports = { value, time -> received.add(value to time) })
        recorder.onDeclaration(hosted)

        recorder.reportHosted("hosted", "Cart", 5L)
        recorder.reportHosted("network", "wifi", 6L)
        recorder.reportHosted("nothing", "x", 7L)

        assertEquals(listOf("Cart" to 5L), received)
        assertEquals(2, telemetry.count(StateCounts.UNDECLARED_UPDATE))
    }

    @Test
    fun `threads reporting concurrently produce gap-free sequence numbers in journal order`() {
        val states = (0 until THREADS).map { StateDeclaration("state-$it", CHANGES_PER_THREAD) }
        states.forEach(recorder::onDeclaration)
        val journal = openJournal()
        val barrier = CyclicBarrier(THREADS)
        val samples = java.util.concurrent.ConcurrentLinkedQueue<StateSnapshot>()
        val done = CountDownLatch(THREADS)
        val reader = thread {
            var last: StateSnapshot? = null
            while (done.count > 0) {
                val seen = recorder.current()
                if (seen !== last) {
                    samples.add(seen)
                    last = seen
                }
            }
        }
        states.forEach { state ->
            thread {
                barrier.await()
                repeat(CHANGES_PER_THREAD) { recorder.onUpdate(StateUpdate(state, StateValue.of("$it"), clock.now())) }
                done.countDown()
            }
        }
        assertTrue(done.await(30, TimeUnit.SECONDS))
        reader.join()

        val total = THREADS * CHANGES_PER_THREAD
        assertEquals((1L..total).toList(), journal.changes.map { it.sequence })
        assertEquals(total.toLong(), recorder.current().sequence)
        states.forEach { state ->
            assertEquals(
                (0 until CHANGES_PER_THREAD).map { "$it" },
                journal.changes.filter { it.name == state.name }.map { it.value.text },
            )
        }

        // every snapshot seen while the threads ran holds exactly what the journal leads to at the snapshot's number
        val replayed = HashMap<String, StateValue>()
        val bySequence = HashMap<Long, Map<String, StateValue>>()
        bySequence[0] = emptyMap()
        journal.changes.forEach { change ->
            replayed[change.name] = change.value
            bySequence[change.sequence] = HashMap(replayed)
        }
        assertFalse(samples.isEmpty())
        samples.forEach { sample -> assertEquals(bySequence[sample.sequence], sample.toMap()) }
    }

    @Test
    fun `a stop reported for a journal the recorder already left is counted once and leaves the current journal alone`() {
        val first = openJournal()
        report(network, "wifi")
        val second = openJournal()
        assertEquals(0, telemetry.count(StateCounts.JOURNAL_STOPPED))

        recorder.onJournalStopped(first)
        recorder.onJournalStopped(first)
        assertEquals(1, telemetry.count(StateCounts.JOURNAL_STOPPED))

        report(network, "none")
        recorder.endJournal()
        assertEquals(listOf(2L), second.changes.map { it.sequence })
        assertEquals(2L, checkNotNull(second.close).lastSequence)
        assertEquals(1, telemetry.count(StateCounts.JOURNAL_STOPPED))
    }

    @Test
    fun `a journal that refuses its close record is counted as stopped, at endJournal and at beginJournal`() {
        RecordingJournal { it !is StateJournalRecord.Close }.also { recorder.beginJournal(it, clock.now()) }
        report(network, "wifi")
        recorder.endJournal()
        assertEquals(1, telemetry.count(StateCounts.JOURNAL_STOPPED))

        RecordingJournal { it !is StateJournalRecord.Close }.also { recorder.beginJournal(it, clock.now()) }
        val next = openJournal()
        assertEquals(2, telemetry.count(StateCounts.JOURNAL_STOPPED))
        report(network, "none")
        assertEquals(listOf(2L), next.changes.map { it.sequence })
    }

    @Test
    fun `a negative change limit behaves as zero`() {
        val negative = StateDeclaration("negative", -5)
        recorder.onDeclaration(negative)
        val journal = openJournal()
        report(negative, "a")
        report(negative, "b")
        recorder.endJournal()

        assertTrue(journal.changes.isEmpty())
        val limit = journal.records.filterIsInstance<StateJournalRecord.LimitReached>().single()
        assertEquals(0, limit.limit)
        assertEquals(2, checkNotNull(journal.close).states.single().refusedChanges)
        assertEquals("b", checkNotNull(recorder.current().valueOf("negative")).text)
    }

    @Test
    fun `dropped counts saturate at Int MAX_VALUE`() {
        val journal = openJournal()
        report(network, "wifi")
        repeat(2) {
            recorder.onUpdate(StateUpdate(network, StateValue.of("wifi"), clock.now(), droppedCount = Int.MAX_VALUE))
        }
        recorder.endJournal()
        assertEquals(Int.MAX_VALUE, checkNotNull(journal.close).states.single().reportedDrops)
    }

    @Test
    fun `packed text grows with the values and is never truncated as a whole`() {
        val states = (0 until 10).map { StateDeclaration("state-$it", 10) }
        states.forEach(recorder::onDeclaration)
        states.forEach { report(it, "v".repeat(STATE_VALUE_MAX_LENGTH)) }
        val packed = recorder.current().packed()
        assertTrue(packed.length > 10 * STATE_VALUE_MAX_LENGTH)
        assertEquals(10, packed.split(";").size)
    }

    @Test
    fun `snapshotAt from other threads returns the snapshot of the requested time or null, never another one`() {
        val journal = openJournal()
        val newest = java.util.concurrent.atomic.AtomicLong(0)
        val wrong = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val found = java.util.concurrent.atomic.AtomicInteger(0)
        val writerDone = CountDownLatch(1)
        val readers = (0 until 4).map { reader ->
            thread {
                var probe = reader.toLong()
                while (writerDone.count > 0) {
                    // times from just inside the history kept down to well outside it
                    val number = (newest.get() - probe % 100).coerceAtLeast(1)
                    probe += 7
                    val snapshot = recorder.snapshotAt(START_MS + number)

                    // change n is made at START_MS + n, and the writer never makes two at one time, so a snapshot found for
                    // that time is numbered n. Before the first change the only one to find is the empty one, numbered 0
                    if (snapshot != null && snapshot.sequence > 0) {
                        found.incrementAndGet()
                        if (snapshot.sequence != number) {
                            wrong.add("asked for $number and got ${snapshot.sequence}")
                        }
                    }
                }
            }
        }
        repeat(SNAPSHOT_RACE_CHANGES) { index ->
            clock.tick(1)
            report(screen, "screen-$index")
            newest.set(index + 1L)
        }
        writerDone.countDown()
        readers.forEach { it.join() }

        assertEquals(emptyList<String>(), wrong.toList())
        assertTrue(found.get() > 0)
        assertEquals(1_000, journal.changes.size)
    }

    private fun openJournal(): RecordingJournal = RecordingJournal().also { recorder.beginJournal(it, clock.now()) }

    private fun report(state: StateDeclaration, value: String) {
        recorder.onUpdate(StateUpdate(state, StateValue.of(value), clock.now()))
    }

    private companion object {
        const val START_MS = 1_700_000_000_000L
        const val THREADS = 8
        const val CHANGES_PER_THREAD = 400
        const val SNAPSHOT_RACE_CHANGES = 20_000
    }
}
