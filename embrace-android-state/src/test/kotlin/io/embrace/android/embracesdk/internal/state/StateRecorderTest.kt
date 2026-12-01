package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.state.journal.ChangeRecord
import io.embrace.android.embracesdk.internal.state.journal.CloseRecord
import io.embrace.android.embracesdk.internal.state.journal.JournalReadResult
import io.embrace.android.embracesdk.internal.state.journal.JournalReader
import io.embrace.android.embracesdk.internal.state.journal.JournalWriter
import io.embrace.android.embracesdk.internal.state.journal.LimitRecord
import io.embrace.android.embracesdk.internal.state.journal.ReadJournal
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class StateRecorderTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var clock: FakeClock
    private lateinit var counts: MutableList<String>
    private lateinit var recorder: StateRecorder
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var worker: BackgroundWorker

    private val network = StateDeclaration("network", 100, emptyList())
    private val screen =
        StateDeclaration("screen-automatic", 1000, listOf("smoothness.dropped_frames", "smoothness.expected_frames"))

    @Before
    fun setUp() {
        clock = FakeClock(1_000)
        counts = mutableListOf()
        errorHandler = FakeErrorHandler()
        recorder = StateRecorder(clock, StateCounter { synchronized(counts) { counts.add(it) } })
        worker = BackgroundWorker(BlockingScheduledExecutorService(clock, blockingMode = false))
        recorder.onDeclaration(network)
        recorder.onDeclaration(screen)
    }

    private fun update(
        declaration: StateDeclaration,
        text: String,
        generated: Boolean = false,
        attrs: Map<String, String> = emptyMap(),
        dropped: Int = 0,
    ) = recorder.onUpdate(StateUpdate(declaration, StateValue.of(text, generated), clock.now(), attrs, dropped))

    private fun journalFile(name: String = "journal"): File = File(folder.root, name)

    private fun writer(file: File = journalFile()) = JournalWriter({ file }, worker, { counts.add(it) }, errorHandler)

    private fun read(file: File = journalFile()): ReadJournal =
        (JournalReader(errorHandler).read(file) as JournalReadResult.Read).journal

    @Test
    fun `only a change takes a number and a repeat or drops take none`() {
        update(network, "unknown")
        update(network, "wifi")
        update(network, "wifi")
        update(network, "wifi", dropped = 3)
        update(screen, "Initializing", generated = true)
        update(screen, "Initializing", generated = false)
        assertEquals(4, recorder.current.seq)
        assertEquals(listOf(StateCounter.REPEAT), counts)
        assertEquals("network=wifi;screen-automatic=Initializing", recorder.current.packed)
    }

    @Test
    fun `values that differ only past the length limit are one value`() {
        val base = "a".repeat(StateText.MAX_VALUE_LENGTH)
        update(network, base + "x")
        update(network, base + "y")
        assertEquals(1, recorder.current.seq)
        assertEquals(StateText.MAX_VALUE_LENGTH, recorder.current.valueOf("network")?.text?.length)
    }

    @Test
    fun `an update for a name that was not declared, or with another declaration, changes nothing`() {
        recorder.onUpdate(StateUpdate(StateDeclaration("power", 100, emptyList()), StateValue.of("low"), clock.now()))
        val impostor = StateDeclaration("network", 100, emptyList())
        recorder.onUpdate(StateUpdate(impostor, StateValue.of("wan"), clock.now()))
        assertEquals(0, recorder.current.seq)
        assertTrue(recorder.current.isEmpty)
        assertEquals(listOf(StateCounter.UNDECLARED_UPDATE, StateCounter.UNDECLARED_UPDATE), counts)
    }

    @Test
    fun `a second declaration of a name and an invalid name are refused`() {
        recorder.onDeclaration(StateDeclaration("network", 5, emptyList()))
        recorder.onDeclaration(StateDeclaration("Bad.Name", 5, emptyList()))
        recorder.onDeclaration(StateDeclaration("", 5, emptyList()))
        recorder.onDeclaration(StateDeclaration("a".repeat(101), 5, emptyList()))
        assertEquals(4, counts.count { it == StateCounter.DECLARATION })
        assertSame(network, recorder.declarationFor("network"))
    }

    @Test
    fun `a declaration keeps at most seven keys, leaving out reserved and repeated ones`() {
        val keys = listOf("emb.app.state.x", "emb.state", "emb.state.y", "a", "b", "a", "c", "d", "e", "f", "g", "h") +
            listOf("k".repeat(1500) + "1", "k".repeat(1500) + "2")
        val declaration = StateDeclaration("thing", -4, keys)
        assertEquals(listOf("a", "b", "c", "d", "e", "f", "g"), declaration.attributeKeys)
        assertEquals(0, declaration.limit)
        val cutKeys = StateDeclaration("other", 1, listOf("k".repeat(1500) + "1", "k".repeat(1500) + "2")).attributeKeys
        assertEquals(1, cutKeys.size)
    }

    @Test
    fun `a change keeps only the attributes its state declared`() {
        recorder.beginJournal(writer(), clock.now())
        update(screen, "Home")
        update(
            screen,
            "Cart",
            attrs = mapOf("smoothness.dropped_frames" to "3", "other" to "x", "emb.app.state.new_value" to "y"),
        )
        recorder.endJournal()
        val change = read().changes.last()
        assertEquals(listOf("smoothness.dropped_frames" to "3"), change.attributes)
        assertEquals("Cart", change.value.text)
    }

    @Test
    fun `changes made with no journal open are numbered, counted for their state and opened with`() {
        update(network, "unknown")
        update(network, "wifi")
        update(screen, "Home")
        recorder.beginJournal(writer(), clock.now())
        recorder.endJournal()
        val journal = read()
        assertEquals(3, journal.open.seq)
        assertEquals(listOf("network" to 2, "screen-automatic" to 1), journal.open.notInSession)
        assertEquals(listOf("network", "screen-automatic"), journal.open.values.map { it.first })
        assertTrue(journal.changes.isEmpty())
    }

    @Test
    fun `a journal opened before any state has a value opens at zero and lists every first value`() {
        recorder.beginJournal(writer(), clock.now())
        update(network, "unknown")
        update(screen, "Initializing", generated = true)
        recorder.endJournal()
        val journal = read()
        assertEquals(0, journal.open.seq)
        assertTrue(journal.open.values.isEmpty())
        assertEquals(listOf(1L, 2L), journal.changes.map { it.seq })
        assertTrue(journal.changes[1].value.generated)
    }

    @Test
    fun `journals chain across a stretch with no part`() {
        val first = journalFile("a")
        val second = journalFile("b")
        recorder.beginJournal(writer(first), clock.now())
        update(network, "wifi")
        update(network, "none")
        recorder.endJournal()
        update(network, "wan")
        update(screen, "Home")
        update(screen, "Cart")
        recorder.beginJournal(writer(second), clock.now())
        recorder.endJournal()
        val closed = read(first).close!!
        val next = read(second).open
        assertEquals(closed.lastSeq + next.notInSession.sumOf { it.second }, next.seq)
    }

    @Test
    fun `switching journals in one step leaves nothing between them`() {
        val first = journalFile("a")
        val second = journalFile("b")
        recorder.beginJournal(writer(first), clock.now())
        update(network, "wifi")
        recorder.switchJournal(writer(second), clock.now())
        update(network, "none")
        recorder.endJournal()
        assertEquals(1, read(first).close!!.lastSeq)
        assertEquals(1, read(second).open.seq)
        assertTrue(read(second).open.notInSession.isEmpty())
        assertEquals(listOf(2L), read(second).changes.map { it.seq })
    }

    @Test
    fun `a state past its own limit keeps its number and value and is counted`() {
        val limited = StateDeclaration("flappy", 2, emptyList())
        recorder.onDeclaration(limited)
        recorder.beginJournal(writer(), clock.now())
        update(limited, "a")
        update(network, "wifi")
        update(limited, "b")
        update(limited, "c")
        update(network, "none")
        update(limited, "d")
        recorder.endJournal()
        val journal = read()
        assertEquals(listOf(1L, 2L, 3L, 5L), journal.changes.map { it.seq })
        assertEquals("d", recorder.current.valueOf("flappy")?.text)
        val limit = journal.limits.single()
        assertEquals("flappy", limit.name)
        assertEquals(2, limit.limit)
        assertEquals(4L, limit.seq)
        val close = journal.close!!
        assertEquals(2, close.refusedTotal)
        val state = close.states.single()
        assertEquals(2, state.refused)
        assertEquals("d", state.finalValue?.text)
        assertEquals(6L, state.finalSeq)
        assertEquals(2, state.ownLimit)
        assertEquals(2, counts.count { it == StateCounter.CHANGE_LIMIT })
    }

    @Test
    fun `the global limit counts listed changes only and is recorded once`() {
        val big = StateDeclaration("big", 50, emptyList())
        val small = StateDeclaration("small", 1, emptyList())
        val limited = StateRecorder(clock, StateCounter { counts.add(it) }, globalLimit = 3)
        limited.onDeclaration(big)
        limited.onDeclaration(small)
        limited.beginJournal(writer(), clock.now())
        limited.onUpdate(StateUpdate(small, StateValue.of("1"), clock.now()))
        limited.onUpdate(StateUpdate(small, StateValue.of("2"), clock.now()))
        repeat(4) { limited.onUpdate(StateUpdate(big, StateValue.of("v$it"), clock.now())) }
        limited.endJournal()
        val journal = read()
        assertEquals(3, journal.changes.size)
        assertEquals(listOf("small", null), journal.limits.map(LimitRecord::name))
        assertEquals(3, journal.close!!.globalLimit)
        assertEquals(2, counts.count { it == StateCounter.GLOBAL_CHANGE_LIMIT })
    }

    @Test
    fun `drops reported with no journal open are counted when the next journal closes`() {
        update(network, "wifi")
        update(network, "wifi", dropped = 4)
        recorder.beginJournal(writer(), clock.now())
        recorder.endJournal()
        val state = read().close!!.states.single()
        assertEquals(4, state.dropped)
        assertNull(state.finalValue)
    }

    @Test
    fun `changes reported from several threads all get distinct numbers in one order`() {
        val declarations = (0 until 4).map { StateDeclaration("s$it", 10_000, emptyList()) }
        declarations.forEach(recorder::onDeclaration)
        val realWorker = BackgroundWorker(Executors.newSingleThreadScheduledExecutor())
        val file = journalFile()
        val journalWriter = JournalWriter({ file }, realWorker, { counts.add(it) }, errorHandler)
        recorder.beginJournal(journalWriter, clock.now())
        val barrier = CyclicBarrier(4)
        val done = CountDownLatch(4)
        val pool = Executors.newFixedThreadPool(4)
        var inconsistent = false
        declarations.forEachIndexed { i, declaration ->
            pool.execute {
                barrier.await()
                repeat(500) { n ->
                    recorder.onUpdate(StateUpdate(declaration, StateValue.of("v$n"), clock.now()))
                    val snapshot = recorder.current
                    if (snapshot.seq < snapshot.size) inconsistent = true
                }
                done.countDown()
            }
        }
        assertTrue(done.await(30, TimeUnit.SECONDS))
        recorder.endJournal()
        realWorker.shutdownAndWait(10_000)
        val journal = read(file)
        assertEquals((1L..2000L).toList(), journal.changes.map(ChangeRecord::seq))
        assertEquals(2000L, (journal.close as CloseRecord).lastSeq)
        assertFalse(inconsistent)
        pool.shutdown()
    }

    @Test
    fun `a published snapshot never changes`() {
        update(network, "wifi")
        val before = recorder.current
        update(network, "none")
        assertEquals("wifi", before.valueOf("network")?.text)
        assertEquals(1, before.seq)
        assertEquals(2, recorder.current.seq)
    }
}
