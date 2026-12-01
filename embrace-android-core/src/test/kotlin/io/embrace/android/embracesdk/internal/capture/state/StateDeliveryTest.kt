package io.embrace.android.embracesdk.internal.capture.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.otel.state.OtelStateCapture
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalCodec
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadResult
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalValue
import io.embrace.android.embracesdk.internal.session.persistence.journal.StateJournalReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class StateDeliveryTest {

    private val telemetry = FakeInternalTelemetryService()
    private val recorder = StateRecorder(FakeClock(), telemetry, FakeErrorHandler(throwOnSdkError = false), null)
    private val errors = FakeErrorHandler(throwOnSdkError = false)
    private val delivery = StateDelivery(OtelStateCapture(recorder, false, false), telemetry, errors)

    @Test
    fun `repeated reads of one part with an unusable journal produce a single count`() {
        val first = part("AAAA0000AAAA0000AAAA0000AAAA0000")
        val second = part("BBBB0000BBBB0000BBBB0000BBBB0000")
        repeat(3) {
            assertNull(delivery.apply(first, JournalReadResult.Unread("version 9"), emptySet()).sessionPartId)
        }
        delivery.apply(second, JournalReadResult.Unread("no version"), null)
        delivery.apply(second, JournalReadResult.Unread("no version"), null)
        assertEquals(2, telemetry.appliedLimits.count { it.first == StateRecorder.JOURNAL_UNREAD })
    }

    @Test
    fun `a part is told apart by its own span even where an earlier span started in another part`() {
        val earlier = "AAAA0000AAAA0000AAAA0000AAAA0000"
        delivery.apply(part(earlier), JournalReadResult.Unread("version 9"), null)
        val later = part("CCCC0000CCCC0000CCCC0000CCCC0000")
        val spanFromEarlier = Span(
            traceId = "cccccccccccccccccccccccccccccccc",
            spanId = "dddddddddddddddd",
            name = "started-in-the-earlier-part",
            attributes = listOf(Attribute("emb.session_part_id", earlier)),
        )
        val withEarlierSpanFirst = later.copy(data = later.data.copy(spans = listOf(spanFromEarlier) + later.data.spans.orEmpty()))
        delivery.apply(withEarlierSpanFirst, JournalReadResult.Unread("version 9"), null)
        assertEquals(2, telemetry.appliedLimits.count { it.first == StateRecorder.JOURNAL_UNREAD })
    }

    @Test
    fun `each read of a part holding a corrupt record reports the error again`() {
        val bytes = JournalCodec.HEADER +
            JournalCodec.encode(JournalRecord.Open(1000, 40, listOf(JournalValue("network", "wifi", false)), emptyList())) +
            byteArrayOf(0, 0, 0, 1, 77)
        val read = StateJournalReader.read(bytes)
        val part = part("DDDD0000DDDD0000DDDD0000DDDD0000")
        repeat(3) { delivery.apply(part, read, null) }
        assertEquals(3, errors.sdkErrorMessages.size)
    }

    @Test
    fun `a corrupt first record makes the journal unusable, counted once, and reports the error on each read`() {
        val read = StateJournalReader.read(JournalCodec.HEADER + byteArrayOf(0, 0, 0, 1, 77))
        val part = part("EEEE0000EEEE0000EEEE0000EEEE0000")
        repeat(3) { delivery.apply(part, read, null) }
        assertEquals(3, errors.sdkErrorMessages.size)
        assertEquals(1, telemetry.appliedLimits.count { it.first == StateRecorder.JOURNAL_UNREAD })
    }

    private fun part(partId: String) = Envelope(
        data = SessionPartPayload(
            spans = listOf(
                Span(
                    traceId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                    spanId = "bbbbbbbbbbbbbbbb",
                    name = "emb-session",
                    startTimeNanos = 1_000_000_000,
                    endTimeNanos = 9_000_000_000,
                    attributes = listOf(Attribute("emb.type", "ux.session"), Attribute("emb.session_part_id", partId)),
                ),
            ),
        ),
    )
}
