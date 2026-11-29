package io.embrace.android.embracesdk.internal.state

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalRead
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class StateJournalDeliveryTest {

    private val telemetry = FakeInternalTelemetryService()
    private val delivery = StateJournalDelivery(telemetry, FakeErrorHandler(throwOnSdkError = false))

    @Test
    fun `a journal that was left unread gives nothing and is counted`() {
        assertNull(delivery.contentsOf(StateJournalRead.Unread("not a version this SDK reads")))

        assertEquals(
            listOf(StateJournalDelivery.JOURNAL_UNREAD_LIMIT_TYPE to AppliedLimitType.DROP),
            telemetry.appliedLimits,
        )
    }

    @Test
    fun `a part with no journal gives nothing and nothing is counted`() {
        assertNull(delivery.contentsOf(StateJournalRead.Absent))
        assertNull(delivery.contentsOf(null))

        assertEquals(emptyList<Pair<String, AppliedLimitType>>(), telemetry.appliedLimits)
    }
}
