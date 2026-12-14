package io.embrace.android.embracesdk.internal.envelope.session

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeCurrentSessionPartSpan
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeProcessStateTracker
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.session.orchestrator.SessionPartSnapshotType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

internal class RedTeamSessionPartPayloadSourceTest {

    // FINDING: throwing otelPayloadMapper.snapshotSpans drops all completed spans from periodic cache payload
    @Test
    fun `finding - failing otelPayloadMapper snapshotSpans must not drop completed spans`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val sessionSpan = FakeCurrentSessionPartSpan().apply { initializeService(1000L) }
        val repo = SpanRepository(errorHandler).apply {
            storeCompletedOtelSpans(listOf(Span(name = "completed-span")))
            trackStartedEmbraceSpan(checkNotNull(sessionSpan.sessionPartSpan))
        }
        val throwingMapper = object : OtelPayloadMapper {
            override fun snapshotSpans(): List<Span> = throw OutOfMemoryError("boom")
            override fun record() = throw OutOfMemoryError("boom")
        }
        val source = SessionPartPayloadSourceImpl(
            symbolMap = null,
            currentSessionPartSpan = sessionSpan,
            spanRepository = repo,
            otelPayloadMapper = throwingMapper,
            processStateTracker = FakeProcessStateTracker(),
            clock = FakeClock(),
            errorHandler = errorHandler,
        )

        val payload = source.getSessionPartPayload(SessionPartSnapshotType.PeriodicCache, false)
        assertNotNull("Completed spans must not be dropped when otelPayloadMapper throws", payload.spans)
        assertEquals(listOf("completed-span"), payload.spans?.map { it.name })
    }

    // FINDING: throwing otelPayloadMapper.record prevents currentSessionPartSpan.endSession from running
    @Test
    fun `finding - failing otelPayloadMapper record must still end the session part span`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val sessionSpan = FakeCurrentSessionPartSpan().apply { initializeService(1000L) }
        val endingSpan = checkNotNull(sessionSpan.sessionPartSpan)
        val repo = SpanRepository(errorHandler).apply {
            trackStartedEmbraceSpan(endingSpan)
        }
        val throwingMapper = object : OtelPayloadMapper {
            override fun snapshotSpans(): List<Span> = emptyList()
            override fun record() = throw OutOfMemoryError("boom")
        }
        val source = SessionPartPayloadSourceImpl(
            symbolMap = null,
            currentSessionPartSpan = sessionSpan,
            spanRepository = repo,
            otelPayloadMapper = throwingMapper,
            processStateTracker = FakeProcessStateTracker(),
            clock = FakeClock(),
            errorHandler = errorHandler,
        )

        source.getSessionPartPayload(SessionPartSnapshotType.NormalEnd, true)
        assertFalse("Session part span must still end when otelPayloadMapper.record throws", endingSpan.isRecording)
    }
}
