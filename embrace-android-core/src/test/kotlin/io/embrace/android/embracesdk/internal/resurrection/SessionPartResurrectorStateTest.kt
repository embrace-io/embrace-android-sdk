package io.embrace.android.embracesdk.internal.resurrection

import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalReadout
import io.embrace.android.embracesdk.internal.state.JournalRecord
import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Tests what a dead process's state journal adds to the spans and the native crash log when its part is resurrected.
 */
internal class SessionPartResurrectorStateTest {

    @Test
    fun `a span left running gets the sequence number of the last change as its end number`() {
        val span = runningSpan(startSeq = 2).withDeadEndSeq(readout(changes = listOf(change(3), change(4), change(5))))

        assertEquals("5", span.attr("emb.app.state.end_seq"))
    }

    @Test
    fun `a span left running without a start number still gets an end number`() {
        val span = runningSpan().withDeadEndSeq(readout(changes = listOf(change(3))))

        assertNull(span.attr("emb.app.state.seq"))
        assertEquals("3", span.attr("emb.app.state.end_seq"))
    }

    @Test
    fun `a span left running gets the first refused change's number as its end number when that is higher`() {
        val readout =
            readout(changes = listOf(change(3)), limits = listOf(JournalRecord.Limit("foreground", 1, 9, 100)))

        assertEquals("9", runningSpan(startSeq = 1).withDeadEndSeq(readout).attr("emb.app.state.end_seq"))
    }

    @Test
    fun `a span left running gets the last change's number as its end number when that is higher than a refused one`() {
        val readout =
            readout(changes = listOf(change(3), change(6)), limits = listOf(JournalRecord.Limit("theme", 1, 4, 100)))

        assertEquals("6", runningSpan().withDeadEndSeq(readout).attr("emb.app.state.end_seq"))
    }

    @Test
    fun `a span left running with no changes since the part opened gets the opening sequence number as its end number`() {
        val readout = readout(openSeq = 8)

        assertEquals("8", runningSpan(startSeq = 3).withDeadEndSeq(readout).attr("emb.app.state.end_seq"))
    }

    @Test
    fun `a span that started at the highest sequence number gets no end number`() {
        val span = runningSpan(startSeq = 5)

        assertSame(span, span.withDeadEndSeq(readout(changes = listOf(change(3), change(5)))))
        assertSame(span, span.withDeadEndSeq(readout(openSeq = 5)))
    }

    @Test
    fun `a span gets no end number when the journal was not read`() {
        val span = runningSpan(startSeq = 1)

        assertSame(span, span.withDeadEndSeq(null))
        assertSame(span, span.withDeadEndSeq(StateJournalReadout(null, emptyList(), emptyList(), null, false)))
    }

    @Test
    fun `an end number keeps the span's other attributes`() {
        val span = runningSpan(startSeq = 1).withDeadEndSeq(readout(changes = listOf(change(2))))

        assertEquals("1", span.attr("emb.app.state.seq"))
        assertEquals("other", span.attr("other"))
    }

    @Test
    fun `the stamp holds each state's last value and the highest sequence number`() {
        val readout = readout(
            values = listOf("foreground" to StateValue.of("yes"), "theme" to StateValue.of("light")),
            changes = listOf(change(1, "foreground", "no"), change(2, "theme", "dark", system = true), change(3, "foreground", "yes")),
        )

        assertEquals(
            mapOf(
                "emb.app.state.seq" to "3",
                "emb.app.state.value.foreground" to "yes",
                "emb.app.state.value.theme" to "dark",
                "emb.app.state.value_type.theme" to "system",
            ),
            deadProcessStamp(readout),
        )
    }

    @Test
    fun `the stamp uses a refused change's number when that is higher`() {
        val readout = readout(
            values = listOf("foreground" to StateValue.of("yes")),
            changes = listOf(change(2, "foreground", "no")),
            limits = listOf(JournalRecord.Limit("foreground", 1, 5, 100)),
        )

        assertEquals("5", deadProcessStamp(readout)["emb.app.state.seq"])
    }

    @Test
    fun `a state that reached its own limit is marked stale and the others are not`() {
        val readout = readout(
            values = listOf("foreground" to StateValue.of("yes"), "theme" to StateValue.of("light")),
            limits = listOf(JournalRecord.Limit("foreground", 1, 5, 100)),
        )

        assertEquals(setOf("emb.app.state.stale.foreground"), staleKeys(deadProcessStamp(readout)))
    }

    @Test
    fun `every state is marked stale when the global limit was reached`() {
        val readout = readout(
            values = listOf("foreground" to StateValue.of("yes"), "theme" to StateValue.of("light")),
            limits = listOf(JournalRecord.Limit(null, 10, 5, 100)),
        )

        assertEquals(
            setOf("emb.app.state.stale.foreground", "emb.app.state.stale.theme"),
            staleKeys(deadProcessStamp(readout)),
        )
        assertEquals("true", deadProcessStamp(readout)["emb.app.state.stale.theme"])
    }

    @Test
    fun `every state is marked stale when the journal stopped`() {
        val readout = readout(
            values = listOf("foreground" to StateValue.of("yes")),
            changes = listOf(change(1, "theme", "dark")),
            stopped = true,
        )

        assertEquals(
            setOf("emb.app.state.stale.foreground", "emb.app.state.stale.theme"),
            staleKeys(deadProcessStamp(readout)),
        )
    }

    @Test
    fun `no state is stale when nothing was refused and the journal did not stop`() {
        val readout = readout(values = listOf("foreground" to StateValue.of("yes")), changes = listOf(change(1)))

        assertEquals(emptySet<String>(), staleKeys(deadProcessStamp(readout)))
    }

    @Test
    fun `the stamp is empty when the opening record could not be read or holds no values`() {
        assertEquals(emptyMap<String, String>(), deadProcessStamp(StateJournalReadout(null, emptyList(), emptyList(), null, false)))
        assertEquals(emptyMap<String, String>(), deadProcessStamp(readout()))
    }

    private fun staleKeys(stamp: Map<String, String>): Set<String> = stamp.keys.filter {
        it.startsWith("emb.app.state.stale.")
    }.toSet()

    private fun change(seq: Long, name: String = "foreground", value: String = "v", system: Boolean = false) =
        JournalRecord.Change(seq, 1_000, name, StateValue.of(value, system), emptyMap())

    private fun readout(
        openSeq: Long = 0,
        values: List<Pair<String, StateValue>> = emptyList(),
        changes: List<JournalRecord.Change> = emptyList(),
        limits: List<JournalRecord.Limit> = emptyList(),
        stopped: Boolean = false,
    ) = StateJournalReadout(JournalRecord.Open(openSeq, 500, values, emptyMap()), changes, limits, null, stopped)

    private fun runningSpan(startSeq: Long? = null) = Span(
        spanId = "aaaaaaaaaaaaaaa1",
        name = "running",
        attributes = listOfNotNull(
            Attribute("other", "other"),
            startSeq?.let { Attribute("emb.app.state.seq", it.toString()) },
        ),
    )

    private fun Span.attr(key: String): String? = attributes?.firstOrNull { it.key == key }?.data
}
