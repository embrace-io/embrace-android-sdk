package io.embrace.android.embracesdk.instrumentation.leaks

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Red-team reproductions for the leak detector findings F11 and F18.
 */
internal class RedTeamLeakFindingsTest {

    private var gcCycleCount: String? = "1"
    private val detector = LeakDetector(
        clock = { 1000L },
        errorHandler = FakeErrorHandler(),
        gcCycleCountReader = { gcCycleCount },
    )

    /** An object that overrides equals, as a View, Activity or WebView subclass may. */
    private class Equatable(val id: Int) {
        override fun equals(other: Any?): Boolean = other is Equatable && other.id == id
        override fun hashCode(): Int = id
    }

    @Test
    fun `F11 an equal second instance attached after the first leaked does not cancel the first one's report`() {
        val first = Equatable(1)
        val second = Equatable(1)
        confirm(first, "first")

        detector.trackOpened(second, TrackingSource.ACTIVITY)
        gcCycleCount = "5"

        assertEquals(listOf("first"), suspects().map { it.token })
        assertNotNull(first)
    }

    @Test
    fun `F11 an equal second instance is tracked on its own`() {
        val first = Equatable(1)
        val second = Equatable(1)
        confirm(first, "first")

        detector.trackOpened(second, TrackingSource.ACTIVITY)
        val ref = detector.trackClosed(second, TrackingSource.ACTIVITY, "second")

        assertNotNull("the second instance's close is tracked", ref)
        assertNotNull(first)
    }

    @Test
    fun `F18 a confirmed leak is still reported when the GC count cannot be read`() {
        gcCycleCount = null
        val leaked = Any()
        confirm(leaked, "token")

        val reported = suspects()
        assertEquals("one suspect is reported", 1, reported.size)
        assertEquals("token", reported.single().token)
        assertNotNull(leaked)
    }

    @Test
    fun `control F18 a confirmed leak is reported when the GC count is read`() {
        val leaked = Any()
        confirm(leaked, "token")
        gcCycleCount = "3"

        assertEquals(1, suspects().size)
        assertNotNull(leaked)
    }

    private fun confirm(referent: Any, token: String) {
        detector.trackOpened(referent, TrackingSource.ACTIVITY)
        val ref = checkNotNull(detector.trackClosed(referent, TrackingSource.ACTIVITY, token))
        val confirmation = checkNotNull(detector.onSentinelReclaimed(ref))
        gcCycleCount = gcCycleCount?.let { "3" }
        assertNull(detector.onSentinelReclaimed(confirmation))
    }

    private fun suspects() = detector.suspects(0L, detector.currentGcCycleCount())
}
