package io.embrace.android.embracesdk.internal.otel.state.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class SdkLogContextFactoryTest {

    private val factory = SdkLogContextFactory()

    @Test
    fun `ordinary SDK logs share one context while nothing is attached to the current one`() {
        val first = factory.create(observedTimeNanos = 1L, timeGiven = false)
        val second = factory.create(observedTimeNanos = 2L, timeGiven = false)
        assertSame(first, second)
        assertEquals(false, first.logMark()?.timeGiven)

        val timed = factory.create(observedTimeNanos = 3L, timeGiven = true)
        assertEquals(3L, timed.logMark()?.observedTimeNanos)
        assertTrue(checkNotNull(timed.logMark()).timeGiven)
    }
}
