package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.internal.state.AppStateReader
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class OtelStateCaptureTest {

    private val reader = object : AppStateReader {
        override fun current(): StateSnapshot = StateSnapshot.EMPTY
        override fun snapshotAt(timeMs: Long): StateSnapshot = StateSnapshot.EMPTY
    }

    @Test
    fun `a dead process's stamp is found only while its crash is sent, and is let go when the send throws`() {
        val capture = OtelStateCapture(reader, appReceivesLogs = true, verboseSpans = false)
        val stamp =
            ForeignStateStamp(StateSnapshot.of(7, listOf("network"), listOf("none"), listOf(false)), emptyList())
        var seen: ForeignStateStamp? = null
        capture.withDeadProcessStamp("part-1", stamp) {
            seen = capture.deadProcessStamp("part-1")
            assertNull(capture.deadProcessStamp("part-2"))
        }
        assertSame(stamp, seen)
        assertNull(capture.deadProcessStamp("part-1"))

        val thrown = runCatching { capture.withDeadProcessStamp("part-1", stamp) { error("send failed") } }
        assertTrue(thrown.isFailure)
        assertNull(capture.deadProcessStamp("part-1"))
    }

    @Test
    fun `span values are released when the span ends, and are only retained with verbose rendering`() {
        val verbose = OtelStateCapture(reader, appReceivesLogs = false, verboseSpans = true)
        val start = StateSnapshot.of(1, listOf("network"), listOf("wifi"), listOf(false))
        verbose.keepVerboseValues("span", start)
        verbose.verboseValues("span")?.end = start.withValueAt(2, 0, "none", false)
        assertEquals(
            mapOf("emb.app.state.value.network" to "wifi", "emb.app.state.end_value.network" to "none"),
            verbose.verboseValues("span")?.attributes(),
        )
        verbose.releaseVerboseValues("span")
        assertEquals(0, verbose.keptVerboseSpanCount())

        val association = OtelStateCapture(reader, appReceivesLogs = true, verboseSpans = false)
        association.keepVerboseValues("span", start)
        assertNull(association.verboseValues("span"))
    }
}
