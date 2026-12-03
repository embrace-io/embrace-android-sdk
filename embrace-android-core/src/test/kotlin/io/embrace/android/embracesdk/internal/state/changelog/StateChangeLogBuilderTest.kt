package io.embrace.android.embracesdk.internal.state.changelog

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import io.embrace.android.embracesdk.internal.session.persistence.state.DecodedStateJournal
import io.embrace.android.embracesdk.internal.state.journal.StateChangeCount
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateTally
import io.embrace.android.embracesdk.internal.state.journal.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Random
import java.util.zip.GZIPOutputStream

internal class StateChangeLogBuilderTest {

    private lateinit var builder: StateChangeLogBuilder

    @Before
    fun setUp() {
        builder = StateChangeLogBuilder()
    }

    @Test
    fun `span ids are a deterministic hash of the session part id`() {
        val span = checkNotNull(builder.build(journal(), sessionPartSpan()))

        // SHA-256 of "states:9218887AEAACE80A1586F66AFE78271A": its first 16 bytes, then its next 8
        assertEquals("b048d5e94b080bd43b2c108f2d64dd33", span.traceId)
        assertEquals("8cfb5d2779d707eb", span.spanId)
        assertEquals(span, builder.build(journal(), sessionPartSpan()))

        val other = checkNotNull(builder.build(journal(), sessionPartSpan(partId = "1A2B3C4D5E6F7A8B9C0D1E2F3A4B5C6D")))
        assertEquals("8bd9d313dc519ba702139df1dd81bdde", other.traceId)
        assertEquals("09e207cbde6c29d8", other.spanId)
    }

    @Test
    fun `state span is a private root span with session bounds and no links`() {
        val span = checkNotNull(builder.build(journal(), sessionPartSpan()))

        assertEquals("emb-states", span.name)
        assertEquals("0000000000000000", span.parentSpanId)
        assertEquals(PART_START_NANOS, span.startTimeNanos)
        assertEquals(PART_END_NANOS, span.endTimeNanos)
        assertNull(span.links)
        with(span.attributeMap()) {
            assertEquals("state", this["emb.type"])
            assertEquals("true", this["emb.private"])
            assertEquals(PROCESS, this["emb.process_identifier"])
            assertEquals(PART_ID, this["emb.session_part_id"])
            assertEquals(USER_SESSION_ID, this["emb.user_session_id"])
        }
        val json = EmbraceSerializer().toJson(span, Span.serializer())
        assertFalse(json, json.contains("\"links\""))
        assertTrue(json, json.contains("\"parent_span_id\":\"0000000000000000\""))
    }

    @Test
    fun `closed journal yields drop counts limits and final values`() {
        val close = StateJournalRecord.Close(
            sequence = 60,
            refusedChanges = 7,
            globalLimit = 10_000,
            tallies = listOf(
                StateTally("network", 4, 2, 100, StateValue("network", "wan", false), 58),
                StateTally("screen-automatic", 0, 0, null, null, null),
                StateTally("power", 0, 3, null, null, null),
                StateTally("placeholder", 1, 0, 5, StateValue("placeholder", "Initializing", true), 60),
            ),
        )
        val span = checkNotNull(builder.build(journal(close = close), sessionPartSpan()))

        assertEquals(Span.Status.UNSET, span.status)
        with(span.attributeMap()) {
            assertFalse(containsKey("emb.app.state.truncated"))
            assertFalse(containsKey("emb.error_code"))
            assertEquals("40", this["emb.app.state.initial_seq"])
            assertEquals("wifi", this["emb.app.state.initial_value.network"])
            assertFalse(containsKey("emb.app.state.initial_value_type.network"))
            assertEquals("Initializing", this["emb.app.state.initial_value.screen-automatic"])
            assertEquals("system", this["emb.app.state.initial_value_type.screen-automatic"])
            assertEquals("3", this["emb.app.state.not_in_session_count.network"])
            assertFalse(containsKey("emb.app.state.not_in_session_count.screen-automatic"))

            assertEquals("7", this["emb.app.state.dropped_changes"])
            assertEquals("10000", this["emb.app.state.global_change_limit"])
            // what a limit refused and what the instrumentation said it dropped are one count
            assertEquals("6", this["emb.app.state.dropped_count.network"])
            assertEquals("100", this["emb.app.state.change_limit.network"])
            assertEquals("wan", this["emb.app.state.final_value.network"])
            assertEquals("58", this["emb.app.state.final_seq.network"])
            assertFalse(containsKey("emb.app.state.final_value_type.network"))
            assertEquals("3", this["emb.app.state.dropped_count.power"])
            assertFalse(containsKey("emb.app.state.change_limit.power"))
            assertFalse(containsKey("emb.app.state.final_value.power"))
            assertEquals("system", this["emb.app.state.final_value_type.placeholder"])
            assertTrue(keys.none { it.endsWith(".screen-automatic") && !it.contains("initial_value") })
        }
    }

    @Test
    fun `per-state drop count saturates where its two parts add up past an int`() {
        val close = StateJournalRecord.Close(
            sequence = 60,
            refusedChanges = Int.MAX_VALUE,
            globalLimit = null,
            tallies = listOf(
                StateTally("network", Int.MAX_VALUE, Int.MAX_VALUE, 100, StateValue("network", "wan", false), 58),
                StateTally("power", 1, Int.MAX_VALUE, 100, StateValue("power", "low", false), 59),
            ),
        )
        val span = checkNotNull(builder.build(journal(close = close), sessionPartSpan()))

        with(span.attributeMap()) {
            assertEquals(Int.MAX_VALUE.toString(), this["emb.app.state.dropped_count.network"])
            assertEquals(Int.MAX_VALUE.toString(), this["emb.app.state.dropped_count.power"])
            assertEquals(Int.MAX_VALUE.toString(), this["emb.app.state.dropped_changes"])
        }
    }

    @Test
    fun `limit record that the journal holds twice is stated once`() {
        val limits = listOf(
            StateJournalRecord.LimitReached("network", 100, 55, 1_055),
            StateJournalRecord.LimitReached(null, 10_000, 56, 1_056),
            StateJournalRecord.LimitReached("network", 100, 57, 1_057),
            StateJournalRecord.LimitReached(null, 10_000, 58, 1_058),
        )
        val span = checkNotNull(builder.build(journal(limits = limits, close = null), sessionPartSpan()))

        val keys = checkNotNull(span.attributes).map { it.key }
        assertEquals(1, keys.count { it == "emb.app.state.change_limit.network" })
        assertEquals(1, keys.count { it == "emb.app.state.global_change_limit" })
    }

    @Test
    fun `unclosed journal yields a truncated error span with reached limits`() {
        val limits = listOf(
            StateJournalRecord.LimitReached("network", 100, 55, 1_055),
            StateJournalRecord.LimitReached(null, 10_000, 56, 1_056),
        )
        val span = checkNotNull(builder.build(journal(limits = limits, close = null), sessionPartSpan()))

        assertEquals(Span.Status.ERROR, span.status)
        with(span.attributeMap()) {
            assertEquals("true", this["emb.app.state.truncated"])
            assertEquals("failure", this["emb.error_code"])
            assertEquals("100", this["emb.app.state.change_limit.network"])
            assertEquals("10000", this["emb.app.state.global_change_limit"])
            // it still has what it opened with
            assertEquals("40", this["emb.app.state.initial_seq"])
            assertEquals("3", this["emb.app.state.not_in_session_count.network"])
            // and nothing of what is only written as a part closes
            assertTrue(keys.none { it.startsWith("emb.app.state.dropped_") || it.startsWith("emb.app.state.final_") })
        }
        assertEquals(PART_END_NANOS, span.endTimeNanos)
    }

    @Test
    fun `changes map to span events in journal order with reporter timestamps`() {
        val changes = listOf(
            StateJournalRecord.Change(41, 2_000, "network", "wan", false, emptyList()),
            StateJournalRecord.Change(42, 1_500, "screen-automatic", "Initializing", true, listOf("frames", "12", "slow", "1")),
        )
        val span = checkNotNull(builder.build(journal(changes = changes), sessionPartSpan()))

        val events = checkNotNull(span.events)
        assertEquals(listOf("emb-state-network", "emb-state-screen-automatic"), events.map { it.name })
        // a reporter's time is kept even where it runs backward
        assertEquals(listOf(2_000_000_000L, 1_500_000_000L), events.map { it.timestampNanos })
        assertEquals(
            listOf(Attribute("emb.app.state.seq", "41"), Attribute("emb.app.state.new_value", "wan")),
            events[0].attributes,
        )
        assertEquals(
            listOf(
                Attribute("emb.app.state.seq", "42"),
                Attribute("emb.app.state.new_value", "Initializing"),
                Attribute("emb.app.state.new_value_type", "system"),
                Attribute("frames", "12"),
                Attribute("slow", "1"),
            ),
            events[1].attributes,
        )
    }

    @Test
    fun `incomplete session span yields no state span or a build failure`() {
        assertNull(builder.build(journal(), sessionPartSpan(partId = null)))
        assertNull(builder.build(journal(), sessionPartSpan(partId = "")))
        assertNull(builder.build(journal(), sessionPartSpan().copy(startTimeNanos = null)))
        assertThrows(IllegalStateException::class.java) {
            builder.build(journal(), sessionPartSpan().copy(endTimeNanos = null))
        }
    }

    @Test
    fun `maximum state span for default limits compresses below the upload cap`() {
        val random = Random(SEED)
        val limits = mapOf("network" to 100, "power" to 100, "screen-automatic" to 1_000)
        var sequence = 0L
        val changes = limits.flatMap { (name, limit) ->
            List(limit) { StateJournalRecord.Change(++sequence, sequence, name, random.text(VALUE_LENGTH), false, emptyList()) }
        }
        val opening = StateJournalRecord.Opening(PROCESS, 0, 1_000, emptyList(), emptyList())
        val close = StateJournalRecord.Close(sequence, 0, null, limits.keys.map { StateTally(it, 0, 0, null, null, null) })
        val span =
            checkNotNull(
                builder.build(DecodedStateJournal(opening, changes, emptyList(), close, false, emptyList(), false), sessionPartSpan()),
            )
        assertEquals(1_200, checkNotNull(span.events).size)

        val compressed = ByteArrayOutputStream()
        GZIPOutputStream(compressed).use { EmbraceSerializer().toJson(span, Span.serializer(), it) }
        assertTrue("compressed to ${compressed.size()} bytes", compressed.size() < UPLOAD_LIMIT_BYTES)
    }

    private fun journal(
        changes: List<StateJournalRecord.Change> = emptyList(),
        limits: List<StateJournalRecord.LimitReached> = emptyList(),
        close: StateJournalRecord.Close? = StateJournalRecord.Close(40, 0, null, emptyList()),
    ) = DecodedStateJournal(OPENING, changes, limits, close, stopShown = false, dropped = emptyList(), readFailed = false)

    private fun sessionPartSpan(partId: String? = PART_ID) = Span(
        traceId = "6c9b1f2ec1d34f3c9a7d0b8e5f2a4c11",
        spanId = "aaaaaaaaaaaaaaaa",
        name = "emb-session",
        startTimeNanos = PART_START_NANOS,
        endTimeNanos = PART_END_NANOS,
        attributes = listOfNotNull(
            Attribute("emb.type", "ux.session"),
            Attribute("emb.process_identifier", PROCESS),
            partId?.let { Attribute("emb.session_part_id", it) },
            Attribute("emb.user_session_id", USER_SESSION_ID),
            Attribute("emb.properties.plan", "pro"),
        ),
    )

    private fun Span.attributeMap(): Map<String, String?> = checkNotNull(attributes).associate {
        checkNotNull(it.key) to it.data
    }

    private fun Random.text(length: Int): String = String(CharArray(length) { ALPHABET[nextInt(ALPHABET.length)] })

    private companion object {
        const val PROCESS = "process-1"
        const val PART_ID = "9218887AEAACE80A1586F66AFE78271A"
        const val USER_SESSION_ID = "2B3C4D5E6F7A8B9C0D1E2F3A4B5C6D7E"
        const val PART_START_NANOS = 1_000_000_000L
        const val PART_END_NANOS = 9_000_000_000L
        const val SEED = 42L
        const val VALUE_LENGTH = 100
        const val UPLOAD_LIMIT_BYTES = 3 * 1024 * 1024
        const val ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

        val OPENING = StateJournalRecord.Opening(
            processIdentifier = PROCESS,
            sequence = 40,
            partStartTimeMs = 1_000,
            values = listOf(StateValue("network", "wifi", false), StateValue("screen-automatic", "Initializing", true)),
            notInSessionCounts = listOf(StateChangeCount("network", 3), StateChangeCount("screen-automatic", 0)),
        )
    }
}
