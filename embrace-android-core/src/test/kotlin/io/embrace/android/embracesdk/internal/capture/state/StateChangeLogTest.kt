package io.embrace.android.embracesdk.internal.capture.state

import io.embrace.android.embracesdk.fakes.TestPlatformSerializer
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.journal.ClosedState
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalAttribute
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalCount
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalValue
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

internal class StateChangeLogTest {

    private val partId = "0123456789ABCDEF0123456789ABCDEF"

    private val partSpan = Span(
        traceId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        spanId = "bbbbbbbbbbbbbbbb",
        name = "emb-session",
        startTimeNanos = 1_000_000_000,
        endTimeNanos = 9_000_000_000,
        attributes = listOf(
            Attribute("emb.type", "ux.session"),
            Attribute("emb.session_part_id", partId),
            Attribute("emb.user_session_id", "user"),
            Attribute("emb.process_identifier", "proc"),
        ),
    )

    private val open = JournalRecord.Open(
        startTimeMs = 1000,
        initialSeq = 40,
        values = listOf(JournalValue("network", "wifi", false), JournalValue("screen", "Initializing", true)),
        notInSessionCounts = listOf(JournalCount("screen", 2), JournalCount("network", 0)),
    )

    @Test
    fun `a closed journal builds one root span whose times and ids derive from the part id`() {
        val journal = StateJournal(
            open = open,
            changes = listOf(
                JournalRecord.Change(41, 2000, "screen", "Cart", false, listOf(JournalAttribute("frames", "3"))),
                JournalRecord.Change(43, 3000, "screen", "Backgrounded", true, emptyList()),
            ),
            limits = listOf(JournalRecord.LimitReached("network", 1, 42, 2500)),
            close = JournalRecord.Close(
                lastSeq = 44,
                refusedTotal = 2,
                globalLimit = null,
                states = listOf(ClosedState("network", 2, 1, 1, JournalValue("network", "none", false), 44)),
            ),
            stopped = false,
            undecodable = false,
        )
        val span = checkNotNull(StateChangeLog.build(partSpan, journal))

        val digest = MessageDigest.getInstance("SHA-256").digest("states:$partId".toByteArray())
        val hex = digest.joinToString("") { "%02x".format(it) }
        assertEquals(hex.substring(0, 32), span.traceId)
        assertEquals(hex.substring(32, 48), span.spanId)
        assertEquals("0000000000000000", span.parentSpanId)
        assertEquals("emb-states", span.name)
        assertEquals(partSpan.startTimeNanos, span.startTimeNanos)
        assertEquals(partSpan.endTimeNanos, span.endTimeNanos)
        assertEquals(Span.Status.UNSET, span.status)
        assertNull(span.links)

        val attrs = span.attributes.orEmpty().associate { it.key to it.data }
        assertEquals("state", attrs["emb.type"])
        assertEquals("true", attrs["emb.private"])
        assertEquals(partId, attrs["emb.session_part_id"])
        assertEquals("user", attrs["emb.user_session_id"])
        assertEquals("proc", attrs["emb.process_identifier"])
        assertEquals("40", attrs["emb.app.state.initial_seq"])
        assertEquals("wifi", attrs["emb.app.state.initial_value.network"])
        assertEquals("system", attrs["emb.app.state.initial_value_type.screen"])
        assertEquals("2", attrs["emb.app.state.not_in_session_count.screen"])
        assertNull(attrs["emb.app.state.not_in_session_count.network"])
        assertEquals("1", attrs["emb.app.state.change_limit.network"])
        assertEquals("2", attrs["emb.app.state.dropped_changes"])
        assertEquals("3", attrs["emb.app.state.dropped_count.network"])
        assertEquals("none", attrs["emb.app.state.final_value.network"])
        assertEquals("44", attrs["emb.app.state.final_seq.network"])
        assertNull(attrs["emb.app.state.truncated"])

        val events = span.events.orEmpty()
        assertEquals(listOf("emb-state-screen", "emb-state-screen"), events.map { it.name })
        assertEquals(2_000_000_000L, events[0].timestampNanos)
        val first = events[0].attributes.orEmpty().associate { it.key to it.data }
        assertEquals(mapOf("emb.app.state.seq" to "41", "emb.app.state.new_value" to "Cart", "frames" to "3"), first)
        assertEquals("system", events[1].attributes.orEmpty().single { it.key == "emb.app.state.new_value_type" }.data)

        assertEquals(span, StateChangeLog.build(partSpan, journal))
    }

    @Test
    fun `an unclosed journal is flagged truncated, reports reached limits, and omits counts and final values`() {
        val journal = StateJournal(
            open = open,
            changes = listOf(JournalRecord.Change(41, 2000, "screen", "Cart", false, emptyList())),
            limits = listOf(JournalRecord.LimitReached(null, 10_000, 42, 2500)),
            close = null,
            stopped = false,
            undecodable = false,
        )
        val span = checkNotNull(StateChangeLog.build(partSpan, journal))
        val attrs = span.attributes.orEmpty().associate { it.key to it.data }
        assertEquals(Span.Status.ERROR, span.status)
        assertEquals("true", attrs["emb.app.state.truncated"])
        assertEquals("failure", attrs["emb.error_code"])
        assertEquals("10000", attrs["emb.app.state.global_change_limit"])
        assertEquals("2", attrs["emb.app.state.not_in_session_count.screen"])
        val missing = attrs.keys.filterNotNull().filter {
            it.startsWith("emb.app.state.dropped") || it.startsWith("emb.app.state.final")
        }
        assertTrue(missing.isEmpty())
    }

    @Test
    fun `a part span with no part id gives no change log`() {
        val noId = partSpan.copy(attributes = partSpan.attributes.orEmpty().filter { it.key != "emb.session_part_id" })
        assertNull(StateChangeLog.build(noId, StateJournal(open, emptyList(), emptyList(), null, false, false)))
    }

    @Test
    fun `the dead process stamp uses each state's latest listed value and flags states affected by a limit or a stopped journal`() {
        val changes = listOf(
            JournalRecord.Change(41, 2000, "screen", "Cart", false, emptyList()),
            JournalRecord.Change(42, 2100, "power", "low", false, emptyList()),
        )
        val ownLimit =
            StateJournal(open, changes, listOf(JournalRecord.LimitReached("network", 1, 43, 1)), null, false, false)
        val (snapshot, stale) = StateChangeLog.deadProcessStamp(ownLimit)
        assertEquals("network=wifi;screen=Cart;power=low", snapshot.packed)
        assertEquals(43L, snapshot.seq)
        assertEquals(listOf("network"), stale)

        val global = StateJournal(open, changes, listOf(JournalRecord.LimitReached(null, 1, 43, 1)), null, false, false)
        assertEquals(listOf("network", "screen", "power"), StateChangeLog.deadProcessStamp(global).second)

        val stopped = StateJournal(open, changes, emptyList(), null, stopped = true, undecodable = false)
        assertEquals(listOf("network", "screen", "power"), StateChangeLog.deadProcessStamp(stopped).second)
        assertTrue(StateChangeLog.deadProcessStamp(StateJournal(open, changes, emptyList(), null, false, false)).second.isEmpty())
    }

    @Test
    fun `a maximal change log with long values compresses to well below the upload size limit`() {
        val random = Random(1)
        fun value() = (1..100).map { ('a'..'z').random(random) }.joinToString("")
        var seq = 0L
        val changes = mutableListOf<JournalRecord.Change>()
        listOf("network" to 100, "power" to 100, "screen-automatic" to 1000).forEach { (name, count) ->
            repeat(count) { changes.add(JournalRecord.Change(++seq, 1000 + seq, name, value(), false, emptyList())) }
        }
        val journal = StateJournal(
            open = JournalRecord.Open(0, 0, emptyList(), emptyList()),
            changes = changes,
            limits = emptyList(),
            close = JournalRecord.Close(seq, 0, null, emptyList()),
            stopped = false,
            undecodable = false,
        )
        val span = checkNotNull(StateChangeLog.build(partSpan, journal))
        assertEquals(1200, span.events?.size)
        val json = TestPlatformSerializer().toJson(span, Span.serializer())
        val compressed = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(json.toByteArray()) } }
        assertTrue("compressed ${compressed.size()} bytes", compressed.size() < 3 * 1024 * 1024)
    }
}
