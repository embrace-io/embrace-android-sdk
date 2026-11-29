package io.embrace.android.embracesdk.internal.state

import org.junit.Assert.assertEquals
import org.junit.Test

internal class DeadPartStateTest {

    private fun opening() = StateJournalRecord.Opening(
        snapshot = StateSnapshot.of(
            4L,
            listOf("a" to StateValue("a0"), "b" to StateValue("b0", generated = true), "c" to StateValue("c0")),
        ),
        partStartTimeMs = 1_000L,
        notInSessionCounts = emptyMap(),
    )

    private fun change(seq: Long, name: String, text: String, generated: Boolean = false) =
        StateJournalRecord.Change(seq, 1_000L + seq, name, StateValue(text, generated), emptyMap())

    private fun contents(
        changes: List<StateJournalRecord.Change> = emptyList(),
        limits: List<StateJournalRecord.LimitReached> = emptyList(),
        stopped: Boolean = false,
    ) = StateJournalContents(opening(), changes, limits, close = null, stopped = stopped)

    private fun DeadPartState.valuesLastListed(): Map<String, StateValue> =
        (0 until lastListed.size).associate { lastListed.name(it) to lastListed.value(it) }

    @Test
    fun `the last listed values are the opening values with each listed change applied`() {
        val state = DeadPartState(
            contents(
                changes = listOf(
                    change(5, "a", "a1"),
                    change(6, "b", "b1"),
                    change(7, "a", "a2", generated = true),
                ),
            ),
        )

        assertEquals(7L, state.highestSeq)
        assertEquals(7L, state.lastListed.seq)
        assertEquals(
            mapOf("a" to StateValue("a2", generated = true), "b" to StateValue("b1"), "c" to StateValue("c0")),
            state.valuesLastListed(),
        )
        assertEquals(emptyList<String>(), state.staleStates)
    }

    @Test
    fun `with no change listed the last listed values are the opening values`() {
        val state = DeadPartState(contents())

        assertEquals(4L, state.highestSeq)
        assertEquals(4L, state.lastListed.seq)
        assertEquals(
            mapOf("a" to StateValue("a0"), "b" to StateValue("b0", generated = true), "c" to StateValue("c0")),
            state.valuesLastListed(),
        )
    }

    @Test
    fun `a state whose own limit was reached is stale and the others are not`() {
        val state = DeadPartState(
            contents(
                changes = listOf(change(5, "a", "a1")),
                limits = listOf(
                    StateJournalRecord.LimitReached("b", 2, 6L, 1_006L),
                    StateJournalRecord.LimitReached("b", 2, 8L, 1_008L),
                    StateJournalRecord.LimitReached("unknown", 2, 9L, 1_009L),
                ),
            ),
        )

        assertEquals(listOf("b"), state.staleStates)
        assertEquals(9L, state.highestSeq)
    }

    @Test
    fun `every state is stale when the limit all states share was reached`() {
        val state = DeadPartState(
            contents(limits = listOf(StateJournalRecord.LimitReached(null, 10_000, 5L, 1_005L))),
        )

        assertEquals(listOf("a", "b", "c"), state.staleStates)
    }

    @Test
    fun `every state is stale when the journal shows that writing to it stopped`() {
        val state = DeadPartState(contents(changes = listOf(change(5, "a", "a1")), stopped = true))

        assertEquals(listOf("a", "b", "c"), state.staleStates)
    }
}
