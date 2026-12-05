package io.embrace.android.embracesdk.internal.session.persistence.state

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.state.journal.StateCountEntry
import io.embrace.android.embracesdk.internal.state.journal.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.journal.StateTally
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

internal class StateChangeLogBuilderImplTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var partDir: File
    private val builder = StateChangeLogBuilderImpl()

    @Before
    fun setUp() {
        partDir = folder.newFolder("part")
    }

    @Test
    fun `the span takes its ids from the part's id and its times and ids from the part's span`() {
        val span = build(opening(sequence = 4), change(5), close(lastSequence = 5))!!

        assertEquals("emb-states", span.name)
        assertEquals("ff6b5f67a6e1579cab3bc9d60a968c58", span.traceId)
        assertEquals("8ae2f620b0ac11a0", span.spanId)
        assertEquals("0000000000000000", span.parentSpanId)
        assertEquals(PART_START_NANOS, span.startTimeNanos)
        assertEquals(PART_END_NANOS, span.endTimeNanos)
        assertEquals(Span.Status.UNSET, span.status)
        assertNull(span.links)
        assertEquals("state", span.attribute("emb.type"))
        assertEquals("true", span.attribute("emb.private"))
        assertEquals(JOURNAL_PROCESS_ID, span.attribute("emb.process_identifier"))
        assertEquals(PART_ID, span.attribute("emb.session_part_id"))
        assertEquals(USER_SESSION_ID, span.attribute("emb.user_session_id"))
        assertNull(span.attribute("emb.app.state.truncated"))
        assertNull(span.attribute("emb.error_code"))
    }

    @Test
    fun `reading a part twice builds the same span`() {
        val records =
            arrayOf(opening(sequence = 4, values = mapOf("network" to value("wifi"))), change(5), close(lastSequence = 5))

        assertEquals(build(*records), build(*records))
    }

    @Test
    fun `the span has each state's opening value and lists each change as an event in the journal's order`() {
        val span = build(
            opening(
                sequence = 40,
                values = mapOf("network" to value("wifi"), "screen-automatic" to value("Initializing", generated = true)),
                notInSession = listOf(StateCountEntry("network", 3)),
            ),
            change(41, name = "screen-automatic", text = "Home", timestampMs = 1_000),
            change(42, name = "network", text = "none", timestampMs = 900),
            change(43, name = "screen-automatic", text = "Backgrounded", generated = true, attributes = mapOf("frames" to "7")),
            close(lastSequence = 43),
        )!!

        assertEquals("40", span.attribute("emb.app.state.initial_seq"))
        assertEquals("wifi", span.attribute("emb.app.state.initial_value.network"))
        assertNull(span.attribute("emb.app.state.initial_value_type.network"))
        assertEquals("Initializing", span.attribute("emb.app.state.initial_value.screen-automatic"))
        assertEquals("system", span.attribute("emb.app.state.initial_value_type.screen-automatic"))
        assertEquals("3", span.attribute("emb.app.state.not_in_session_count.network"))
        assertNull(span.attribute("emb.app.state.not_in_session_count.screen-automatic"))
        assertNull(span.attribute("emb.app.state.dropped_changes"))

        val events = span.events!!
        assertEquals(
            listOf("emb-state-screen-automatic", "emb-state-network", "emb-state-screen-automatic"),
            events.map {
                it.name
            },
        )
        assertEquals(listOf(1_000_000_000L, 900_000_000L), events.take(2).map { it.timestampNanos })
        assertEquals(
            listOf(Attribute("emb.app.state.seq", "41"), Attribute("emb.app.state.new_value", "Home")),
            events[0].attributes,
        )
        assertEquals(
            listOf(
                Attribute("emb.app.state.seq", "43"),
                Attribute("emb.app.state.new_value", "Backgrounded"),
                Attribute("emb.app.state.new_value_type", "system"),
                Attribute("frames", "7"),
            ),
            events[2].attributes,
        )
    }

    @Test
    fun `a part that closed states what its journal does not list as the close holds it`() {
        val span = build(
            opening(sequence = 0),
            change(1, name = "network"),
            limit("network", 99, 2),
            close(
                lastSequence = 9,
                refusedChanges = 5,
                globalLimit = 10_000,
                tallies = listOf(
                    StateTally("network", 4, 3, ownLimit = 1, finalValue = value("none"), finalSequence = 8),
                    StateTally("screen", 1, 0, ownLimit = null, finalValue = value("Splash", generated = true), finalSequence = 9),
                    StateTally("power", 0, 2, ownLimit = null, finalValue = null, finalSequence = null),
                ),
            ),
        )!!

        assertEquals("5", span.attribute("emb.app.state.dropped_changes"))
        assertEquals("10000", span.attribute("emb.app.state.global_change_limit"))
        assertEquals("7", span.attribute("emb.app.state.dropped_count.network"))
        // the close's value stands, whatever the limit record written earlier says
        assertEquals("1", span.attribute("emb.app.state.change_limit.network"))
        assertEquals("none", span.attribute("emb.app.state.final_value.network"))
        assertEquals("8", span.attribute("emb.app.state.final_seq.network"))
        assertEquals("1", span.attribute("emb.app.state.dropped_count.screen"))
        assertNull(span.attribute("emb.app.state.change_limit.screen"))
        assertEquals("Splash", span.attribute("emb.app.state.final_value.screen"))
        assertEquals("system", span.attribute("emb.app.state.final_value_type.screen"))
        assertEquals("2", span.attribute("emb.app.state.dropped_count.power"))
        assertNull(span.attribute("emb.app.state.final_value.power"))
        assertNull(span.attribute("emb.app.state.final_seq.power"))
        assertEquals(Span.Status.UNSET, span.status)
    }

    @Test
    fun `a limit record adds nothing to a part that closed`() {
        val span = build(opening(sequence = 0), limit("network", 3, 4), limit(null, 10, 5), close(lastSequence = 5))!!

        assertNull(span.attribute("emb.app.state.change_limit.network"))
        assertNull(span.attribute("emb.app.state.global_change_limit"))
    }

    @Test
    fun `a part with no close is flagged as incomplete and as a failure and states each limit once from its first record`() {
        val span = build(
            opening(sequence = 2, notInSession = listOf(StateCountEntry("screen", 2))),
            change(3, name = "network"),
            limit("network", 1, 4),
            limit("network", 50, 5),
            limit(null, 10_000, 6),
        )!!

        assertEquals(Span.Status.ERROR, span.status)
        assertEquals("failure", span.attribute("emb.error_code"))
        assertEquals("true", span.attribute("emb.app.state.truncated"))
        assertEquals("1", span.attribute("emb.app.state.change_limit.network"))
        assertEquals("10000", span.attribute("emb.app.state.global_change_limit"))
        assertEquals("2", span.attribute("emb.app.state.not_in_session_count.screen"))
        assertNull(span.attribute("emb.app.state.dropped_changes"))
        assertTrue(span.attributes!!.none { it.key!!.startsWith("emb.app.state.dropped_count.") })
        assertTrue(span.attributes!!.none { it.key!!.startsWith("emb.app.state.final_") })
    }

    @Test
    fun `a change the reader dropped leaves a gap in the numbers with no mark on the span`() {
        journalFile(partDir).writeBytes(
            StateJournalWriter.VERSION_HEADER +
                opening(sequence = 0).toFrame() +
                change(1).toFrame() +
                byteArrayOf(0x12, 0x03, 0x12, 0x05, 1) +
                change(3).toFrame() +
                close(lastSequence = 3).toFrame(),
        )

        val span = builder.build(read(), sessionPartSpan())!!
        assertEquals(listOf("1", "3"), span.events!!.map { it.attributes!!.first().data })
        assertEquals(Span.Status.UNSET, span.status)
        assertNull(span.attribute("emb.app.state.truncated"))
        assertNull(span.attribute("emb.app.state.dropped_changes"))
        assertFalse(span.attributes!!.any { it.key!!.contains("limit") || it.key!!.contains("dropped") })
    }

    @Test
    fun `no span is built when the part's span lacks a part id or a start time`() {
        val contents = contents(opening(sequence = 0), close(lastSequence = 0))

        assertNull(builder.build(contents, sessionPartSpan(partId = null)))
        assertNull(builder.build(contents, sessionPartSpan(partId = "")))
        assertNull(builder.build(contents, sessionPartSpan(startTimeNanos = null)))
    }

    @Test
    fun `the span carries no process identifier when the part's span has none or a blank one`() {
        val contents = contents(opening(sequence = 0), close(lastSequence = 0))

        assertNull(builder.build(contents, sessionPartSpan(processIdentifier = null))!!.attribute("emb.process_identifier"))
        assertNull(builder.build(contents, sessionPartSpan(processIdentifier = ""))!!.attribute("emb.process_identifier"))
    }

    private fun build(vararg records: StateJournalRecord): Span? = builder.build(contents(*records), sessionPartSpan())

    private fun contents(vararg records: StateJournalRecord): StateJournalContents {
        journalFile(partDir).delete()
        val writer = journalWriter(partDir)
        records.forEach { writer.append(it, null) }
        writer.close()
        return read()
    }

    private fun read(): StateJournalContents {
        val reader = StateJournalReader(FakeErrorHandler(throwOnSdkError = false))
        return (reader.read(partSource(partDir)) as StateJournalReadResult.Read).contents
    }

    private fun sessionPartSpan(
        partId: String? = PART_ID,
        processIdentifier: String? = JOURNAL_PROCESS_ID,
        startTimeNanos: Long? = PART_START_NANOS,
    ) = Span(
        traceId = "a".repeat(32),
        spanId = "b".repeat(16),
        name = "emb-session",
        startTimeNanos = startTimeNanos,
        endTimeNanos = PART_END_NANOS,
        attributes = listOfNotNull(
            partId?.let { Attribute("emb.session_part_id", it) },
            processIdentifier?.let { Attribute("emb.process_identifier", it) },
            Attribute("emb.user_session_id", USER_SESSION_ID),
            Attribute("emb.type", "ux.session"),
        ),
    )

    private fun Span.attribute(key: String): String? = attributes?.firstOrNull { it.key == key }?.data

    private companion object {
        const val PART_ID = "8CB4C22C53FEAE50D94E97B2A94E6B1E"
        const val USER_SESSION_ID = "0F1E2D3C4B5A69788796A5B4C3D2E1F0"
        const val PART_START_NANOS = 1_700_000_000_000_000_000L
        const val PART_END_NANOS = 1_700_000_100_000_000_000L
    }
}
