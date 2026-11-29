package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.internal.clock.millisToNanos
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

internal class StateChangeLogTest {

    private companion object {
        const val PART_ID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val USER_SESSION_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val PROCESS_ID = "cccccccccccccccccccccccccccccccc"
        const val START_MS = 1_700_000_000_000L
        const val END_MS = START_MS + 60_000L
    }

    private fun sessionPartSpan(sessionPartId: String? = PART_ID) = Span(
        traceId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
        spanId = "aaaaaaaaaaaaaaa1",
        name = "emb-session",
        startTimeNanos = START_MS.millisToNanos(),
        endTimeNanos = END_MS.millisToNanos(),
        status = Span.Status.UNSET,
        attributes = listOfNotNull(
            Attribute("emb.type", "ux.session"),
            Attribute("emb.process_identifier", PROCESS_ID),
            sessionPartId?.let { Attribute("emb.session_part_id", it) },
            Attribute("emb.user_session_id", USER_SESSION_ID),
        ),
    )

    private fun opening(
        values: List<Pair<String, StateValue>> = emptyList(),
        seq: Long = if (values.isEmpty()) 0L else values.size.toLong(),
        counts: Map<String, Int> = emptyMap(),
    ) = StateJournalRecord.Opening(StateSnapshot.of(seq, values), START_MS, counts)

    private fun change(
        seq: Long,
        name: String,
        value: StateValue,
        timeMs: Long = START_MS + seq,
        attributes: Map<String, String> = emptyMap(),
    ) = StateJournalRecord.Change(seq, timeMs, name, value, attributes)

    private fun close(
        lastSeq: Long = 10L,
        refused: Int = 0,
        globalLimit: Int? = null,
        states: List<StateCloseEntry> = emptyList(),
    ) = StateJournalRecord.Close(lastSeq, refused, globalLimit, states)

    private fun contents(
        opening: StateJournalRecord.Opening = opening(),
        changes: List<StateJournalRecord.Change> = emptyList(),
        limits: List<StateJournalRecord.LimitReached> = emptyList(),
        close: StateJournalRecord.Close? = close(),
    ) = StateJournalContents(opening, changes, limits, close, stopped = false)

    private fun build(contents: StateJournalContents, part: Span = sessionPartSpan()): Span =
        checkNotNull(buildStateChangeLog(contents, part))

    private fun Span.attributeMap(): Map<String, String?> = checkNotNull(attributes).associate {
        it.key.orEmpty() to it.data
    }

    private fun Span.attribute(key: String): String? = attributeMap()[key]

    private fun entry(
        name: String,
        refused: Int = 0,
        reportedDrops: Int = 0,
        ownLimit: Int? = null,
        finalValue: StateValue? = null,
        lastSeqInPart: Long = 0L,
    ) = StateCloseEntry(name, refused, reportedDrops, ownLimit, finalValue, lastSeqInPart)

    @Test
    fun `the span describes the session part it was built for`() {
        val span = build(contents())

        assertEquals("emb-states", span.name)
        assertEquals("state", span.attribute("emb.type"))
        assertEquals("true", span.attribute("emb.private"))
        assertEquals(START_MS.millisToNanos(), span.startTimeNanos)
        assertEquals(END_MS.millisToNanos(), span.endTimeNanos)
        assertEquals(PROCESS_ID, span.attribute("emb.process_identifier"))
        assertEquals(PART_ID, span.attribute("emb.session_part_id"))
        assertEquals(USER_SESSION_ID, span.attribute("emb.user_session_id"))
        assertEquals("0000000000000000", span.parentSpanId)
        assertEquals(emptyList<Any>(), span.links)
    }

    @Test
    fun `the ids come from the session part id and building twice gives the same span`() {
        val digest = MessageDigest.getInstance("SHA-256").digest("states:$PART_ID".toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        val contents = contents(changes = listOf(change(1, "a", StateValue("x"))))

        val span = build(contents)

        assertEquals(hex.substring(0, 32), span.traceId)
        assertEquals(hex.substring(32, 48), span.spanId)
        assertEquals(span, build(contents))
    }

    @Test
    fun `a session part span with no session part id gives no span`() {
        assertNull(buildStateChangeLog(contents(), sessionPartSpan(sessionPartId = null)))
    }

    @Test
    fun `the opening gives every state's initial value and only the counts above zero`() {
        val values = listOf("a" to StateValue("one"), "b" to StateValue("two", generated = true))
        val span = build(contents(opening = opening(values, seq = 7L, counts = mapOf("a" to 3, "b" to 0))))

        assertEquals("7", span.attribute("emb.app.state.initial_seq"))
        assertEquals("one", span.attribute("emb.app.state.initial_value.a"))
        assertEquals("two", span.attribute("emb.app.state.initial_value.b"))
        assertNull(span.attribute("emb.app.state.initial_value_type.a"))
        assertEquals("system", span.attribute("emb.app.state.initial_value_type.b"))
        assertEquals("3", span.attribute("emb.app.state.not_in_session_count.a"))
        assertNull(span.attribute("emb.app.state.not_in_session_count.b"))
    }

    @Test
    fun `an opening with no values has sequence zero and no initial values`() {
        val keys = build(contents()).attributeMap().keys

        assertEquals("0", build(contents()).attribute("emb.app.state.initial_seq"))
        assertTrue(keys.none { it.startsWith("emb.app.state.initial_value") })
    }

    @Test
    fun `each change is an event in order named for the state and timed at the change`() {
        val changes = listOf(
            change(2, "a", StateValue("x"), timeMs = START_MS + 5, attributes = mapOf("reason" to "tap")),
            change(3, "b", StateValue("y", generated = true), timeMs = START_MS + 9),
        )
        val events = checkNotNull(build(contents(changes = changes)).events)

        assertEquals(listOf("emb-state-a", "emb-state-b"), events.map { it.name })
        assertEquals(listOf((START_MS + 5).millisToNanos(), (START_MS + 9).millisToNanos()), events.map { it.timestampNanos })
        assertEquals(
            mapOf(
                "emb.app.state.seq" to "2",
                "emb.app.state.new_value" to "x",
                "reason" to "tap",
            ),
            checkNotNull(events[0].attributes).associate { it.key to it.data },
        )
        assertEquals(
            mapOf(
                "emb.app.state.seq" to "3",
                "emb.app.state.new_value" to "y",
                "emb.app.state.new_value_type" to "system",
            ),
            checkNotNull(events[1].attributes).associate { it.key to it.data },
        )
    }

    @Test
    fun `a close completes the span and says what the journal does not list`() {
        val close = close(
            lastSeq = 40L,
            refused = 6,
            globalLimit = 10_000,
            states = listOf(
                entry("a", refused = 4, reportedDrops = 2, ownLimit = 100, finalValue = StateValue("z", true), lastSeqInPart = 39L),
                entry("b", reportedDrops = 5),
                entry("c", refused = 1, finalValue = StateValue("plain"), lastSeqInPart = 38L),
            ),
        )
        val span = build(contents(close = close))

        assertEquals(Span.Status.UNSET, span.status)
        assertNull(span.attribute("emb.app.state.truncated"))
        assertNull(span.attribute("emb.error_code"))
        assertEquals("6", span.attribute("emb.app.state.dropped_changes"))
        assertEquals("10000", span.attribute("emb.app.state.global_change_limit"))

        assertEquals("6", span.attribute("emb.app.state.dropped_count.a"))
        assertEquals("100", span.attribute("emb.app.state.change_limit.a"))
        assertEquals("z", span.attribute("emb.app.state.final_value.a"))
        assertEquals("system", span.attribute("emb.app.state.final_value_type.a"))
        assertEquals("39", span.attribute("emb.app.state.final_seq.a"))

        // a state with only reported drops has a count and no final value
        assertEquals("5", span.attribute("emb.app.state.dropped_count.b"))
        assertNull(span.attribute("emb.app.state.change_limit.b"))
        assertNull(span.attribute("emb.app.state.final_value.b"))
        assertNull(span.attribute("emb.app.state.final_seq.b"))

        assertEquals("1", span.attribute("emb.app.state.dropped_count.c"))
        assertEquals("plain", span.attribute("emb.app.state.final_value.c"))
        assertNull(span.attribute("emb.app.state.final_value_type.c"))
        assertEquals("38", span.attribute("emb.app.state.final_seq.c"))
    }

    @Test
    fun `a close with nothing refused adds no counts or limits`() {
        val keys = build(contents(close = close(lastSeq = 3L))).attributeMap().keys

        assertTrue(keys.none { it.startsWith("emb.app.state.dropped") })
        assertTrue(keys.none { it.startsWith("emb.app.state.change_limit") })
        assertTrue(keys.none { it.startsWith("emb.app.state.final") })
        assertTrue("emb.app.state.global_change_limit" !in keys)
    }

    @Test
    fun `an unclosed journal is flagged truncated and reports the limits found in its records`() {
        val limits = listOf(
            StateJournalRecord.LimitReached("a", 100, 12L, START_MS + 12),
            StateJournalRecord.LimitReached(null, 10_000, 13L, START_MS + 13),
        )
        val span = build(contents(opening = opening(counts = mapOf("a" to 2)), limits = limits, close = null))

        assertEquals(Span.Status.ERROR, span.status)
        assertEquals("failure", span.attribute("emb.error_code"))
        assertEquals("true", span.attribute("emb.app.state.truncated"))
        assertEquals("100", span.attribute("emb.app.state.change_limit.a"))
        assertEquals("10000", span.attribute("emb.app.state.global_change_limit"))
        assertEquals("2", span.attribute("emb.app.state.not_in_session_count.a"))
        val keys = span.attributeMap().keys
        assertTrue(keys.none { it.startsWith("emb.app.state.dropped") })
        assertTrue(keys.none { it.startsWith("emb.app.state.final") })
    }

    @Test
    fun `every attribute value is a string`() {
        val values = listOf("a" to StateValue("one"))
        val span = build(
            contents(
                opening = opening(values, counts = mapOf("a" to 1)),
                changes = listOf(change(2, "a", StateValue("two"), attributes = mapOf("k" to "v"))),
                close = close(
                    refused = 1,
                    globalLimit = 5,
                    states = listOf(entry("a", refused = 1, ownLimit = 3, finalValue = StateValue("two"), lastSeqInPart = 2L)),
                ),
            ),
        )

        val all = checkNotNull(span.attributes) + checkNotNull(span.events).flatMap { checkNotNull(it.attributes) }
        assertTrue(all.isNotEmpty())
        assertTrue(all.all { it.key != null && it.data != null })
    }
}
