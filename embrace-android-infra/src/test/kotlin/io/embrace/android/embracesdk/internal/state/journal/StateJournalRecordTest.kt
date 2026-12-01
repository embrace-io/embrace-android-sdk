package io.embrace.android.embracesdk.internal.state.journal

import io.embrace.android.embracesdk.internal.state.StateValue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StateJournalRecordTest {

    @Test
    fun `a listener added after resolution is called at once`() {
        val record = change(1, "a")
        record.resolve(false)
        record.resolve(true)
        var outcome: Boolean? = null
        record.setResolutionListener { outcome = it }
        assertNotNull(outcome)
        assertFalse(checkNotNull(outcome))

        val unsettled = change(2, "b")
        var later: Boolean? = null
        unsettled.setResolutionListener { later = it }
        assertNull(later)
        unsettled.resolve(true)
        assertTrue(checkNotNull(later))
    }

    private fun change(sequence: Long, value: String) =
        StateJournalRecord.Change(sequence, 0L, "network", StateValue.of(value), emptyList())
}
