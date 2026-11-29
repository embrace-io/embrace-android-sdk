package io.embrace.android.embracesdk.internal.session.persistence

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.state.JournalRecord
import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ChangeLogSpanTest {

    private companion object {
        const val PART_ID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val START_NANOS = 1_726_739_283_136_000_000L
        const val END_NANOS = 1_726_739_284_136_000_000L

        val sessionSpan = Span(
            traceId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
            spanId = "aaaaaaaaaaaaaaa1",
            name = "emb-session",
            startTimeNanos = START_NANOS,
            endTimeNanos = END_NANOS,
            status = Span.Status.UNSET,
            attributes = listOf(
                Attribute("emb.type", "ux.session"),
                Attribute("emb.process_identifier", "process-1"),
                Attribute("emb.session_part_id", PART_ID),
                Attribute("emb.user_session_id", "user-session-1"),
            ),
        )
    }

    @Test
    fun `the ids come from a hash of the part id and are the same each time`() {
        // computed independently with sha256 of "states:" followed by the id
        assertEquals("9c5647209c5b12a5938d3cb96f13825d" to "0807bcac06cb1cd1", changeLogIds(PART_ID))
        assertEquals("2bbf075f036fc654186047517c8d575f" to "191d1df01ad415ce", changeLogIds("abc"))

        val first = buildChangeLogSpan(closedReadout(), sessionSpan)
        val second = buildChangeLogSpan(closedReadout(), sessionSpan)
        assertEquals(first, second)
        assertEquals(changeLogIds(PART_ID).first, first?.traceId)
        assertEquals(changeLogIds(PART_ID).second, first?.spanId)
    }

    @Test
    fun `the change log is a private span of the state type that takes its ids and times from the session part span`() {
        val span = checkNotNull(buildChangeLogSpan(closedReadout(), sessionSpan))

        assertEquals("emb-states", span.name)
        assertEquals("0000000000000000", span.parentSpanId)
        assertEquals(START_NANOS, span.startTimeNanos)
        assertEquals(END_NANOS, span.endTimeNanos)
        assertEquals("state", span.attr("emb.type"))
        assertEquals("true", span.attr("emb.private"))
        assertEquals("process-1", span.attr("emb.process_identifier"))
        assertEquals(PART_ID, span.attr("emb.session_part_id"))
        assertEquals("user-session-1", span.attr("emb.user_session_id"))
    }

    @Test
    fun `a session part span with no part id gives no change log`() {
        val noId = sessionSpan.copy(attributes = sessionSpan.attributes?.filterNot { it.key == "emb.session_part_id" })
        assertNull(buildChangeLogSpan(closedReadout(), noId))
    }

    @Test
    fun `a journal with no opening gives no change log`() {
        val readout = StateJournalReadout(null, emptyList(), emptyList(), null, false)
        assertNull(buildChangeLogSpan(readout, sessionSpan))
    }

    @Test
    fun `the opening record gives the initial sequence number and values, and only nonzero counts`() {
        val open = journalOpen(
            seq = 7,
            values = listOf("foreground" to StateValue.of("yes"), "session-token" to StateValue.of("abc", system = true)),
            notInSession = mapOf("foreground" to 3, "theme" to 0),
        )
        val span = checkNotNull(buildChangeLogSpan(readout(open, close = journalClose(7)), sessionSpan))

        assertEquals("7", span.attr("emb.app.state.initial_seq"))
        assertEquals("yes", span.attr("emb.app.state.initial_value.foreground"))
        assertNull(span.attr("emb.app.state.initial_value_type.foreground"))
        assertEquals("abc", span.attr("emb.app.state.initial_value.session-token"))
        assertEquals("system", span.attr("emb.app.state.initial_value_type.session-token"))
        assertEquals("3", span.attr("emb.app.state.not_in_session_count.foreground"))
        assertNull(span.attr("emb.app.state.not_in_session_count.theme"))
    }

    @Test
    fun `each change is an event, in order, at the time it was reported`() {
        val changes = listOf(
            journalChange(1, "foreground", "no", timeMs = 1_726_739_283_500L, attributes = mapOf("reason" to "tap")),
            journalChange(2, "theme", "dark", timeMs = 1_726_739_283_900L, system = true),
        )
        val span =
            checkNotNull(buildChangeLogSpan(readout(journalOpen(), changes, close = journalClose(2)), sessionSpan))

        val events = checkNotNull(span.events)
        assertEquals(listOf("emb-state-foreground", "emb-state-theme"), events.map { it.name })
        assertEquals(1_726_739_283_500_000_000L, events[0].timestampNanos)
        assertEquals(1_726_739_283_900_000_000L, events[1].timestampNanos)
        val first = checkNotNull(events[0].attributes).associate { it.key to it.data }
        assertEquals("1", first["emb.app.state.seq"])
        assertEquals("no", first["emb.app.state.new_value"])
        assertNull(first["emb.app.state.new_value_type"])
        assertEquals("tap", first["reason"])
        val second = checkNotNull(events[1].attributes).associate { it.key to it.data }
        assertEquals("2", second["emb.app.state.seq"])
        assertEquals("dark", second["emb.app.state.new_value"])
        assertEquals("system", second["emb.app.state.new_value_type"])
    }

    @Test
    fun `a closed journal lists its drops, limits and final values and is neither incomplete nor failed`() {
        val close = journalClose(
            lastSeq = 40,
            droppedChanges = 5,
            states = listOf(
                stateClose("foreground", count = 4, finalValue = "yes", limit = 3, finalSeq = 38),
                stateClose("theme", count = 1, finalValue = "dark", system = true),
            ),
            globalLimit = 30,
        )
        val span = checkNotNull(buildChangeLogSpan(readout(journalOpen(), close = close), sessionSpan))

        assertEquals("5", span.attr("emb.app.state.dropped_changes"))
        assertEquals("30", span.attr("emb.app.state.global_change_limit"))
        assertEquals("4", span.attr("emb.app.state.dropped_count.foreground"))
        assertEquals("3", span.attr("emb.app.state.change_limit.foreground"))
        assertEquals("yes", span.attr("emb.app.state.final_value.foreground"))
        assertEquals("38", span.attr("emb.app.state.final_seq.foreground"))
        assertEquals("1", span.attr("emb.app.state.dropped_count.theme"))
        assertNull(span.attr("emb.app.state.change_limit.theme"))
        assertEquals("dark", span.attr("emb.app.state.final_value.theme"))
        assertEquals("system", span.attr("emb.app.state.final_value_type.theme"))
        assertNull(span.attr("emb.app.state.final_seq.theme"))
        assertNull(span.attr("emb.app.state.truncated"))
        assertNull(span.attr("emb.error_code"))
        assertEquals(Span.Status.UNSET, span.status)
    }

    @Test
    fun `a journal with nothing refused lists no drops or limits`() {
        val span = checkNotNull(buildChangeLogSpan(closedReadout(), sessionSpan))

        assertNull(span.attr("emb.app.state.dropped_changes"))
        assertNull(span.attr("emb.app.state.global_change_limit"))
        assertTrue(checkNotNull(span.attributes).none { it.key?.startsWith("emb.app.state.dropped_count.") == true })
    }

    @Test
    fun `a journal with no close is incomplete and failed, and lists the limits reached without counts or final values`() {
        val open = journalOpen(notInSession = mapOf("foreground" to 2))
        val limits = listOf(JournalRecord.Limit("foreground", 3, 9, 1), JournalRecord.Limit(null, 30, 10, 2))
        val span = checkNotNull(buildChangeLogSpan(readout(open, listOf(journalChange(1)), limits), sessionSpan))

        assertCutShort(span)
        assertEquals("3", span.attr("emb.app.state.change_limit.foreground"))
        assertEquals("30", span.attr("emb.app.state.global_change_limit"))
        assertEquals("2", span.attr("emb.app.state.not_in_session_count.foreground"))
        assertEquals(1, checkNotNull(span.events).size)
    }

    @Test
    fun `a journal that stopped is incomplete even if it holds a close`() {
        val readout =
            readout(journalOpen(), close = journalClose(0, 2, listOf(stateClose("a", 2, "x"))), stopped = true)
        val span = checkNotNull(buildChangeLogSpan(readout, sessionSpan))

        assertCutShort(span)
        assertNull(span.attr("emb.app.state.dropped_changes"))
        assertNull(span.attr("emb.app.state.dropped_count.a"))
        assertNull(span.attr("emb.app.state.final_value.a"))
    }

    private fun assertCutShort(span: Span) {
        assertEquals("true", span.attr("emb.app.state.truncated"))
        assertEquals(Span.Status.ERROR, span.status)
        assertEquals("failure", span.attr("emb.error_code"))
        assertNull(span.attr("emb.app.state.dropped_changes"))
        assertTrue(checkNotNull(span.attributes).none { it.key?.startsWith("emb.app.state.dropped_count.") == true })
        assertTrue(checkNotNull(span.attributes).none { it.key?.startsWith("emb.app.state.final_value.") == true })
    }

    private fun closedReadout() = readout(journalOpen(), close = journalClose(0))

    private fun readout(
        open: JournalRecord.Open,
        changes: List<JournalRecord.Change> = emptyList(),
        limits: List<JournalRecord.Limit> = emptyList(),
        close: JournalRecord.Close? = null,
        stopped: Boolean = false,
    ) = StateJournalReadout(open, changes, limits, close, stopped)

    private fun Span.attr(key: String): String? = attributes?.firstOrNull { it.key == key }?.data
}
