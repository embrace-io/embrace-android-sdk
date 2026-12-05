package io.embrace.android.embracesdk.internal.state.changelog

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.ReadJournal
import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class ChangeLogBuilderTest {

    private val builder = ChangeLogBuilder()
    private val partId = "0123456789ABCDEF0123456789ABCDEF"
    private val partSpan = Span(
        traceId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        spanId = "bbbbbbbbbbbbbbbb",
        name = "emb-session",
        startTimeNanos = 1_000_000_000L,
        endTimeNanos = 9_000_000_000L,
        attributes = listOf(
            Attribute("emb.type", "ux.session"),
            Attribute("emb.process_identifier", "process-a"),
            Attribute("emb.session_part_id", partId),
            Attribute("emb.user_session_id", "user-session"),
        ),
    )
    private val opening = JournalRecord.Opening(
        processIdentifier = "process-a",
        seq = 40,
        partStartMs = 1_000,
        values = listOf(
            JournalRecord.NamedValue("network", StateValue("wifi", false)),
            JournalRecord.NamedValue("screen-automatic", StateValue("Initializing", true)),
        ),
        notInSessionCounts = listOf(JournalRecord.NamedCount("network", 2)),
    )
    private val changes = listOf(
        JournalRecord.Change(41, 2_000, "screen-automatic", StateValue("CartActivity", false), mapOf("smoothness.dropped_frames" to "3")),
        JournalRecord.Change(43, 3_000, "network", StateValue("none", false), emptyMap()),
    )

    @Test
    fun `trace and span ids derive deterministically from the session part id`() {
        val span = build(close = null)
        assertEquals("d76f50783fd6b690c975ead39aacb0c7", span.traceId)
        assertEquals("a2ad8c251d811531", span.spanId)
        assertEquals("0000000000000000", span.parentSpanId)
        assertNull(span.links)
        assertEquals("emb-states", span.name)
        assertEquals(1_000_000_000L, span.startTimeNanos)
        assertEquals(9_000_000_000L, span.endTimeNanos)
    }

    @Test
    fun `a part read twice gives the same change log`() {
        assertEquals(build(close = null), build(close = null))
    }

    @Test
    fun `change log holds opening values and counts then changes in order`() {
        val span = build(close = close())
        val attributes = span.attributes.orEmpty().associate { it.key to it.data }
        assertEquals("state", attributes["emb.type"])
        assertEquals("true", attributes["emb.private"])
        assertEquals("process-a", attributes["emb.process_identifier"])
        assertEquals(partId, attributes["emb.session_part_id"])
        assertEquals("user-session", attributes["emb.user_session_id"])
        assertEquals("40", attributes["emb.app.state.initial_seq"])
        assertEquals("wifi", attributes["emb.app.state.initial_value.network"])
        assertEquals("Initializing", attributes["emb.app.state.initial_value.screen-automatic"])
        assertEquals("system", attributes["emb.app.state.initial_value_type.screen-automatic"])
        assertEquals("2", attributes["emb.app.state.not_in_session_count.network"])
        assertEquals(Span.Status.UNSET, span.status)

        val events = span.events.orEmpty()
        assertEquals(listOf("emb-state-screen-automatic", "emb-state-network"), events.map { it.name })
        assertEquals(listOf(2_000_000_000L, 3_000_000_000L), events.map { it.timestampNanos })
        val first = events[0].attributes.orEmpty().associate { it.key to it.data }
        val expected = mapOf(
            "emb.app.state.seq" to "41",
            "emb.app.state.new_value" to "CartActivity",
            "smoothness.dropped_frames" to "3",
        )
        assertEquals(expected, first)
    }

    @Test
    fun `a closed change log states what its close holds`() {
        val attributes = build(close = close()).attributes.orEmpty().associate { it.key to it.data }
        assertEquals("1", attributes["emb.app.state.dropped_changes"])
        assertEquals("1", attributes["emb.app.state.dropped_count.network"])
        assertEquals("2", attributes["emb.app.state.dropped_count.screen-automatic"])
        assertEquals("100", attributes["emb.app.state.change_limit.network"])
        assertEquals("none", attributes["emb.app.state.final_value.network"])
        assertEquals("43", attributes["emb.app.state.final_seq.network"])
        assertNull(attributes["emb.app.state.final_value.screen-automatic"])
        assertNull(attributes["emb.app.state.truncated"])
        assertNull(attributes["emb.app.state.global_change_limit"])
    }

    @Test
    fun `truncated change log lists each hit limit once and has error status`() {
        val limits = listOf(
            JournalRecord.Limit("network", 100, 42, 2_500),
            JournalRecord.Limit("network", 7, 44, 3_500),
            JournalRecord.Limit(null, 10_000, 45, 4_000),
        )
        val span = build(close = null, limits = limits)
        val attributes = span.attributes.orEmpty().associate { it.key to it.data }
        assertEquals("true", attributes["emb.app.state.truncated"])
        assertEquals("failure", attributes["emb.error_code"])
        assertEquals("100", attributes["emb.app.state.change_limit.network"])
        assertEquals("10000", attributes["emb.app.state.global_change_limit"])
        assertNull(attributes["emb.app.state.dropped_changes"])
        assertEquals("2", attributes["emb.app.state.not_in_session_count.network"])
        assertEquals(Span.Status.ERROR, span.status)
    }

    @Test
    fun `a part span with no part id, an empty one or no start time gives no change log`() {
        val journal = ReadJournal(opening, changes, emptyList(), null, showsStopped = false, failedPartWay = false)
        val withoutPartId = partSpan.attributes?.filterNot { it.key == "emb.session_part_id" }
        assertNull(builder.build(journal, partSpan.copy(attributes = withoutPartId)))
        assertNull(builder.build(journal, partSpan.copy(attributes = listOf(Attribute("emb.session_part_id", "")))))
        assertNull(builder.build(journal, partSpan.copy(startTimeNanos = null)))
    }

    @Test
    fun `empty process identifier on the part span is omitted from the change log`() {
        val journal = ReadJournal(opening, changes, emptyList(), null, showsStopped = false, failedPartWay = false)
        val span = partSpan.copy(
            attributes = partSpan.attributes?.map { if (it.key == "emb.process_identifier") Attribute(it.key, "") else it },
        )
        assertNull(builder.build(journal, span)?.attributes?.firstOrNull { it.key == "emb.process_identifier" })
    }

    private fun build(close: JournalRecord.Close?, limits: List<JournalRecord.Limit> = emptyList()): Span = checkNotNull(
        builder.build(ReadJournal(opening, changes, limits, close, showsStopped = false, failedPartWay = false), partSpan),
    )

    private fun close() = JournalRecord.Close(
        lastSeq = 43,
        refusedTotal = 1,
        states = listOf(
            JournalRecord.StateClose("network", refused = 1, dropped = 0, ownLimit = 100, StateValue("none", false), 43),
            JournalRecord.StateClose("screen-automatic", refused = 0, dropped = 2, ownLimit = null, finalValue = null, finalSeq = null),
        ),
        globalLimit = null,
    )
}
