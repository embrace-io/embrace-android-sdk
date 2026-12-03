package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class StateChangeLogBuilderTest {

    private val builder = StateChangeLogBuilder()

    @Test
    fun `ids derive from the part id and the span is an unlinked root`() {
        val span = checkNotNull(builder.build(contents(close = close()), partSpan))

        assertEquals("d76f50783fd6b690c975ead39aacb0c7", span.traceId)
        assertEquals("a2ad8c251d811531", span.spanId)
        assertEquals("0000000000000000", span.parentSpanId)
        assertNull(span.links)
        assertEquals("emb-states", span.name)
        assertEquals(PART_START_NANOS, span.startTimeNanos)
        assertEquals(PART_END_NANOS, span.endTimeNanos)
    }

    @Test
    fun `the build is deterministic`() {
        val contents = contents(changes = listOf(change(1), change(2)), close = close())
        assertEquals(builder.build(contents, partSpan), builder.build(contents, partSpan))
    }

    @Test
    fun `a part span with no part id gives no change log`() {
        val noPartId = partSpan.copy(attributes = partSpan.attributes?.filterNot { it.key == "emb.session_part_id" })
        assertNull(builder.build(contents(close = close()), noPartId))
    }

    @Test
    fun `a part span lacking its start time yields no change log`() {
        assertNull(builder.build(contents(close = close()), partSpan.copy(startTimeNanos = null)))
    }

    @Test
    fun `a whole change log carries what the part opened and closed with`() {
        val close = StateJournalRecord.Close(
            lastSeq = 9,
            refusedTotal = 4,
            states = listOf(
                StateJournalRecord.ClosedState("network", 3, 1, 100, StateEntry("network", "none", false), 9),
                StateJournalRecord.ClosedState("power", 0, 2, null, null, null),
            ),
            globalLimit = 500,
        )
        val span = checkNotNull(builder.build(contents(changes = listOf(change(1)), close = close), partSpan))

        assertEquals(Span.Status.UNSET, span.status)
        assertEquals(
            listOf(
                "emb.process_identifier" to PROCESS_ID,
                "emb.session_part_id" to PART_ID,
                "emb.user_session_id" to USER_SESSION_ID,
                "emb.type" to "state",
                "emb.private" to "true",
                "emb.app.state.initial_seq" to "0",
                "emb.app.state.initial_value.network" to "wifi",
                "emb.app.state.initial_value.power" to "normal",
                "emb.app.state.initial_value_type.power" to "system",
                "emb.app.state.not_in_session_count.power" to "2",
                "emb.app.state.dropped_changes" to "4",
                "emb.app.state.dropped_count.network" to "4",
                "emb.app.state.change_limit.network" to "100",
                "emb.app.state.final_value.network" to "none",
                "emb.app.state.final_seq.network" to "9",
                "emb.app.state.dropped_count.power" to "2",
                "emb.app.state.global_change_limit" to "500",
            ),
            span.attributes?.map { it.key to it.data },
        )
    }

    @Test
    fun `a truncated log carries the reached limits and no totals`() {
        val limits = listOf(
            StateJournalRecord.Limit("network", 100, 5, START_MS),
            StateJournalRecord.Limit(null, 500, 7, START_MS),
            StateJournalRecord.Limit("network", 100, 8, START_MS),
        )
        val span =
            checkNotNull(builder.build(contents(changes = listOf(change(1)), limits = limits, close = null), partSpan))

        assertEquals(Span.Status.ERROR, span.status)
        val attributes = span.attributes.orEmpty().associate { it.key to it.data }
        assertEquals("failure", attributes["emb.error_code"])
        assertEquals("true", attributes["emb.app.state.truncated"])
        assertEquals("100", attributes["emb.app.state.change_limit.network"])
        assertEquals("500", attributes["emb.app.state.global_change_limit"])
        assertEquals("2", attributes["emb.app.state.not_in_session_count.power"])
        assertEquals(1, span.attributes.orEmpty().count { it.key == "emb.app.state.change_limit.network" })
        assertNull(attributes["emb.app.state.dropped_changes"])
        assertNull(attributes.keys.firstOrNull { it?.startsWith("emb.app.state.final_value.") == true })
    }

    @Test
    fun `each change becomes an event at its reported time`() {
        val generated = StateJournalRecord.Change(2, START_MS + 20, "power", "low", true, mapOf("emb.app.state.frame" to "main"))
        val span =
            checkNotNull(builder.build(contents(changes = listOf(change(1), generated), close = close()), partSpan))

        val events = checkNotNull(span.events)
        assertEquals(listOf("emb-state-network", "emb-state-power"), events.map { it.name })
        assertEquals((START_MS + 10) * NANOS_PER_MILLI, events[0].timestampNanos)
        assertEquals(
            listOf(
                Attribute("emb.app.state.seq", "2"),
                Attribute("emb.app.state.new_value", "low"),
                Attribute("emb.app.state.new_value_type", "system"),
                Attribute("emb.app.state.frame", "main"),
            ),
            events[1].attributes,
        )
    }

    @Test
    fun `events are capped at ten thousand`() {
        val changes = (1L..10_001L).map { StateJournalRecord.Change(it, START_MS, "network", "v$it", false, emptyMap()) }
        val span = checkNotNull(builder.build(contents(changes = changes, close = close()), partSpan))

        assertEquals(10_000, span.events?.size)
        assertEquals("emb-state-network", span.events?.last()?.name)
    }

    private fun contents(
        changes: List<StateJournalRecord.Change> = emptyList(),
        limits: List<StateJournalRecord.Limit> = emptyList(),
        close: StateJournalRecord.Close?,
    ) = StateJournalContents(OPENING, changes, limits, close, showsStop = false, readFailed = false)

    private companion object {
        const val PART_ID = "0123456789ABCDEF0123456789ABCDEF"
        const val USER_SESSION_ID = "FEDCBA9876543210FEDCBA9876543210"
        const val PROCESS_ID = "a1b2c3d4"
        const val START_MS = 1_700_000_000_000L
        const val NANOS_PER_MILLI = 1_000_000L
        const val PART_START_NANOS = START_MS * NANOS_PER_MILLI
        const val PART_END_NANOS = (START_MS + 60_000) * NANOS_PER_MILLI

        val OPENING = StateJournalRecord.Opening(
            processIdentifier = "test-process",
            seq = 0,
            startTimeMs = START_MS,
            entries = listOf(StateEntry("network", "wifi", false), StateEntry("power", "normal", true)),
            notInSessionCounts = mapOf("power" to 2, "network" to 0),
        )

        val partSpan = Span(
            traceId = "11111111111111111111111111111111",
            spanId = "2222222222222222",
            name = "emb-session",
            startTimeNanos = PART_START_NANOS,
            endTimeNanos = PART_END_NANOS,
            attributes = listOf(
                Attribute("emb.type", "ux.session"),
                Attribute("emb.user_session_id", USER_SESSION_ID),
                Attribute("emb.session_part_id", PART_ID),
                Attribute("emb.process_identifier", PROCESS_ID),
            ),
        )

        fun change(seq: Long) = StateJournalRecord.Change(seq, START_MS + seq * 10, "network", "cell$seq", false, emptyMap())

        fun close() = StateJournalRecord.Close(0, 0, emptyList(), null)
    }
}
