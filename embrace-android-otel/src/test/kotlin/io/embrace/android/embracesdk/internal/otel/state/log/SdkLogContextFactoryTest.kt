package io.embrace.android.embracesdk.internal.otel.state.log

import io.embrace.android.embracesdk.internal.state.DeadProcessState
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class SdkLogContextFactoryTest {

    private val factory = SdkLogContextFactory()

    @Test
    fun `ordinary SDK logs share one context while nothing is attached to the current one`() {
        val first = factory.create(observedTimeNanos = 1L, timeGiven = false, deadProcessState = null)
        val second = factory.create(observedTimeNanos = 2L, timeGiven = false, deadProcessState = null)
        assertSame(first, second)
        assertEquals(false, first.logMark()?.timeGiven)

        val timed = factory.create(observedTimeNanos = 3L, timeGiven = true, deadProcessState = null)
        assertEquals(3L, timed.logMark()?.observedTimeNanos)
        assertTrue(checkNotNull(timed.logMark()).timeGiven)
        assertFalse(checkNotNull(timed.logMark()).aboutEarlierProcess)

        // a log about an earlier process gets a mark of its own, whether or not that process's state is known
        val earlier =
            factory.create(observedTimeNanos = 4L, timeGiven = false, deadProcessState = null, aboutEarlierProcess = true)
        assertTrue(checkNotNull(earlier.logMark()).aboutEarlierProcess)
        val dead = DeadProcessState(StateSnapshot.EMPTY, emptySet())
        assertTrue(checkNotNull(factory.create(5L, timeGiven = false, deadProcessState = dead).logMark()).aboutEarlierProcess)
    }
}
