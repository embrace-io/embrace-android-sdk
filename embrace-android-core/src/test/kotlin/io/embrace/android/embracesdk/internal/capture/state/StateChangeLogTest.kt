package io.embrace.android.embracesdk.internal.capture.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalContents
import io.embrace.android.embracesdk.internal.state.NamedStateCount
import io.embrace.android.embracesdk.internal.state.NamedStateValue
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateJournalProgress
import io.embrace.android.embracesdk.internal.state.StateJournalRecord
import io.embrace.android.embracesdk.internal.state.StateJournalSink
import io.embrace.android.embracesdk.internal.state.StateTally
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Random
import java.util.zip.GZIPOutputStream

internal class StateChangeLogTest {

    private val partSpan = Span(
        traceId = "11111111111111111111111111111111",
        spanId = "2222222222222222",
        parentSpanId = "0000000000000000",
        name = "emb-session",
        startTimeNanos = 1_000_000_000L,
        endTimeNanos = 9_000_000_000L,
        status = Span.Status.UNSET,
        attributes = listOf(
            Attribute("emb.type", "ux.session"),
            Attribute("emb.process_identifier", "cc2cf88e06f8fdc6"),
            Attribute("emb.session_part_id", PART_ID),
            Attribute("emb.user_session_id", "USERSESSION"),
            Attribute("emb.cold_start", "true"),
        ),
    )

    private val opening = StateJournalRecord.Opening(
        sequence = 40,
        startTimeMs = 1000,
        values = listOf(
            NamedStateValue("network", StateValue("wifi")),
            NamedStateValue("screen-automatic", StateValue("Initializing", true)),
        ),
        notInSessionCounts = listOf(NamedStateCount("screen-automatic", 2)),
    )

    private val changes = listOf(
        StateJournalRecord.Change(
            41,
            1500,
            "screen-automatic",
            StateValue("CartActivity"),
            linkedMapOf("smoothness.dropped_frames" to "3", "smoothness.expected_frames" to "120"),
        ),
        StateJournalRecord.Change(42, 1400, "network", StateValue("none"), emptyMap()),
        StateJournalRecord.Change(45, 2000, "screen-automatic", StateValue("Backgrounded", true), emptyMap()),
    )

    @Test
    fun `a journal that was ended becomes a private span that covers the part and lists each change in order`() {
        val span = journal(close = StateJournalRecord.Close(45, 0, emptyList(), null)).toChangeLogSpan(partSpan)!!

        assertEquals("emb-states", span.name)
        assertEquals("0000000000000000", span.parentSpanId)
        assertEquals(1_000_000_000L, span.startTimeNanos)
        assertEquals(9_000_000_000L, span.endTimeNanos)
        assertEquals(Span.Status.UNSET, span.status)
        assertNull(span.links)
        assertEquals(
            linkedMapOf(
                "emb.type" to "state",
                "emb.private" to "true",
                "emb.process_identifier" to "cc2cf88e06f8fdc6",
                "emb.session_part_id" to PART_ID,
                "emb.user_session_id" to "USERSESSION",
                "emb.app.state.initial_seq" to "40",
                "emb.app.state.initial_value.network" to "wifi",
                "emb.app.state.initial_value.screen-automatic" to "Initializing",
                "emb.app.state.initial_value_type.screen-automatic" to "system",
                "emb.app.state.not_in_session_count.screen-automatic" to "2",
            ),
            span.attributeMap(),
        )

        val events = span.events!!
        assertEquals(
            listOf("emb-state-screen-automatic", "emb-state-network", "emb-state-screen-automatic"),
            events.map {
                it.name
            },
        )
        // an event keeps the time its change was reported with, even where that runs backwards
        assertEquals(listOf(1_500_000_000L, 1_400_000_000L, 2_000_000_000L), events.map { it.timestampNanos })
        assertEquals(
            listOf(
                listOf(
                    "emb.app.state.seq" to "41",
                    "emb.app.state.new_value" to "CartActivity",
                    "smoothness.dropped_frames" to "3",
                    "smoothness.expected_frames" to "120",
                ),
                listOf("emb.app.state.seq" to "42", "emb.app.state.new_value" to "none"),
                listOf(
                    "emb.app.state.seq" to "45",
                    "emb.app.state.new_value" to "Backgrounded",
                    "emb.app.state.new_value_type" to "system",
                ),
            ),
            events.map { event -> event.attributes!!.map { it.key!! to it.data!! } },
        )
    }

    @Test
    fun `the span's ids come from the part's id alone`() {
        val first = journal(close = null).toChangeLogSpan(partSpan)!!
        val again = journal(close = StateJournalRecord.Close(45, 0, emptyList(), null)).toChangeLogSpan(partSpan)!!
        val hash = MessageDigest.getInstance("SHA-256").digest("states:$PART_ID".toByteArray())
        val hex = hash.joinToString("") { "%02x".format(it) }

        assertEquals(hex.substring(0, 32), first.traceId)
        assertEquals(hex.substring(32, 48), first.spanId)
        assertEquals(first.traceId, again.traceId)
        assertEquals(first.spanId, again.spanId)
        assertEquals("a7aafe15e19caacf207a7eb2bcb5070e", first.traceId)
        assertEquals("b285bcbf3b3bd827", first.spanId)
    }

    @Test
    fun `drop tallies and final values come solely from the closing entry`() {
        val close = StateJournalRecord.Close(
            lastSequence = 50,
            refusedChanges = 5,
            states = listOf(
                StateTally("screen-automatic", 3, 1, 1000, StateValue("Backgrounded", true), 50),
                StateTally("network", 2, 0, null, StateValue("lte"), 48),
                StateTally("power", 0, 4, null, null, null),
            ),
            globalLimit = 10_000,
        )
        val attributes = journal(close = close).toChangeLogSpan(partSpan)!!.attributeMap()

        assertEquals("5", attributes["emb.app.state.dropped_changes"])
        assertEquals("10000", attributes["emb.app.state.global_change_limit"])
        assertEquals("4", attributes["emb.app.state.dropped_count.screen-automatic"])
        assertEquals("1000", attributes["emb.app.state.change_limit.screen-automatic"])
        assertEquals("Backgrounded", attributes["emb.app.state.final_value.screen-automatic"])
        assertEquals("system", attributes["emb.app.state.final_value_type.screen-automatic"])
        assertEquals("50", attributes["emb.app.state.final_seq.screen-automatic"])
        assertEquals("2", attributes["emb.app.state.dropped_count.network"])
        assertNull(attributes["emb.app.state.change_limit.network"])
        assertEquals("lte", attributes["emb.app.state.final_value.network"])
        assertNull(attributes["emb.app.state.final_value_type.network"])
        assertEquals("48", attributes["emb.app.state.final_seq.network"])
        assertEquals("4", attributes["emb.app.state.dropped_count.power"])
        assertNull(attributes["emb.app.state.final_value.power"])
        assertNull(attributes["emb.app.state.final_seq.power"])
        assertNull(attributes["emb.app.state.truncated"])
    }

    @Test
    fun `a journal that was never ended is a failed span that says so and still names the limits reached`() {
        val limits = listOf(
            StateJournalRecord.LimitReached("network", 100, 43, 1600),
            StateJournalRecord.LimitReached(null, 10_000, 44, 1700),
        )
        val span = journal(close = null, limits = limits).toChangeLogSpan(partSpan)!!
        val attributes = span.attributeMap()

        assertEquals(Span.Status.ERROR, span.status)
        assertEquals("true", attributes["emb.app.state.truncated"])
        assertEquals("failure", attributes["emb.error_code"])
        assertEquals("100", attributes["emb.app.state.change_limit.network"])
        assertEquals("10000", attributes["emb.app.state.global_change_limit"])
        assertEquals("2", attributes["emb.app.state.not_in_session_count.screen-automatic"])
        assertTrue(attributes.keys.none { it.startsWith("emb.app.state.dropped") || it.startsWith("emb.app.state.final") })
        assertEquals(3, span.events!!.size)
    }

    @Test
    fun `a journal that opens empty gives the span no initial values`() {
        val empty = StateJournalRecord.Opening(0, 1000, emptyList(), emptyList())
        val first = StateJournalRecord.Change(1, 1100, "network", StateValue("unknown"), emptyMap())
        val contents =
            StateJournalContents(empty, listOf(first), emptyList(), StateJournalRecord.Close(1, 0, emptyList(), null), false)
        val span = contents.toChangeLogSpan(partSpan)!!

        assertEquals("0", span.attributeMap()["emb.app.state.initial_seq"])
        assertTrue(span.attributeMap().keys.none { it.startsWith("emb.app.state.initial_value") })
        assertEquals("1", span.events!!.single().attributes!!.first { it.key == "emb.app.state.seq" }.data)
    }

    @Test
    fun `no span is built for a part span that carries no part id`() {
        val withoutId = partSpan.copy(attributes = partSpan.attributes!!.filterNot { it.key == "emb.session_part_id" })
        val blankId = partSpan.copy(attributes = withoutId.attributes!! + Attribute("emb.session_part_id", ""))
        assertNull(journal(close = null).toChangeLogSpan(withoutId))
        assertNull(journal(close = null).toChangeLogSpan(blankId))
        assertNull(journal(close = null).toChangeLogSpan(partSpan.copy(attributes = null)))
    }

    @Test
    fun `the stamp for a dead process holds the final value found for every state and flags the ones that may be out of date`() {
        val plain = journal(close = null).toDeadProcessStamp()!!
        assertEquals(listOf("network", "screen-automatic"), plain.names)
        assertEquals(listOf(StateValue("none"), StateValue("Backgrounded", true)), plain.values)
        assertEquals(45L, plain.sequence)
        assertTrue(plain.staleNames.isEmpty())

        // a state past its own limit may have changed again without being listed
        val ownLimit = listOf(StateJournalRecord.LimitReached("network", 100, 47, 1600))
        val past = journal(close = null, limits = ownLimit).toDeadProcessStamp()!!
        assertEquals(setOf("network"), past.staleNames)
        assertEquals(47L, past.sequence)

        // past the shared limit, and where writing stopped while the process ran on, any state may have
        val shared = listOf(StateJournalRecord.LimitReached(null, 10_000, 46, 1600))
        assertEquals(setOf("network", "screen-automatic"), journal(close = null, limits = shared).toDeadProcessStamp()!!.staleNames)
        assertEquals(setOf("network", "screen-automatic"), journal(close = null, stopped = true).toDeadProcessStamp()!!.staleNames)

        val noValues = StateJournalRecord.Opening(0, 1000, emptyList(), emptyList())
        assertNull(StateJournalContents(noValues, emptyList(), emptyList(), null, false).toDeadProcessStamp())
    }

    private fun journal(
        close: StateJournalRecord.Close?,
        limits: List<StateJournalRecord.LimitReached> = emptyList(),
        stopped: Boolean = false,
    ) = StateJournalContents(opening, changes, limits, close, stopped)

    @Test
    fun `the fullest change log three states with the usual limits can fill compresses to well under the upload limit`() {
        val clock = FakeClock(START_MS)
        val recorder = StateRecorder(clock, FakeInternalTelemetryService())
        val declarations = listOf(
            StateDeclaration("network", 100),
            StateDeclaration("power", 100),
            StateDeclaration("screen-automatic", 1000, listOf("smoothness.dropped_frames", "smoothness.expected_frames")),
        )
        declarations.forEach(recorder::onDeclaration)
        val random = Random(7)
        fun randomValue() = String(CharArray(100) { VALUE_CHARS[random.nextInt(VALUE_CHARS.length)] })
        declarations.forEach { recorder.onUpdate(StateUpdate(it, randomValue(), false, clock.now())) }

        val records = ArrayList<StateJournalRecord>()
        val sink = object : StateJournalSink {
            override val progress = StateJournalProgress()
            override fun append(ordinal: Int, record: StateJournalRecord) {
                records.add(record)
            }
        }
        recorder.openJournal(sink, clock.now())
        declarations.forEach { declaration ->
            // one more than the state's limit, so that the limit, the count and the final value are stated as well
            repeat(declaration.maxChangesInPart + 1) {
                clock.tick(1)
                val attributes = declaration.attributeKeys.associateWith { random.nextInt(1000).toString() }
                recorder.onUpdate(StateUpdate(declaration, randomValue(), false, clock.now(), attributes))
            }
        }
        recorder.closeJournal()

        val contents = StateJournalContents(
            opening = records.first() as StateJournalRecord.Opening,
            changes = records.filterIsInstance<StateJournalRecord.Change>(),
            limits = records.filterIsInstance<StateJournalRecord.LimitReached>(),
            close = records.last() as StateJournalRecord.Close,
            stoppedWhileRunning = false,
        )
        val span = checkNotNull(contents.toChangeLogSpan(partSpan))
        assertEquals(1200, span.events?.size)
        assertEquals("3", span.attributeMap()["emb.app.state.dropped_changes"])
        assertEquals(3, span.attributeMap().keys.count { it.startsWith("emb.app.state.final_value.") })

        val envelope = Envelope(data = SessionPartPayload(spans = listOf(partSpan, span)))
        val compressed = ByteArrayOutputStream()
        GZIPOutputStream(compressed).use { stream ->
            EmbraceSerializer().toJson(envelope, Envelope.serializer(SessionPartPayload.serializer()), stream)
        }
        assertTrue("${compressed.size()} bytes", compressed.size() < UPLOAD_LIMIT_BYTES)
        // random values barely compress, so anything far below their own size would mean the values were not written
        assertTrue("${compressed.size()} bytes", compressed.size() > 1200 * 50)
    }

    private fun Span.attributeMap(): Map<String, String> = attributes!!.associateTo(LinkedHashMap()) {
        it.key!! to it.data!!
    }

    private companion object {
        const val PART_ID = "AD5E0F1B6C7D4E8F9A0B1C2D3E4F5A6B"
        const val START_MS = 1_700_000_000_000L
        const val UPLOAD_LIMIT_BYTES = 3 * 1024 * 1024
        const val VALUE_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789/-_ "
    }
}
