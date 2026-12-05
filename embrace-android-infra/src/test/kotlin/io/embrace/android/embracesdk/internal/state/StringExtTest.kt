package io.embrace.android.embracesdk.internal.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StringExtTest {

    @Test
    fun `a value over 2000 characters keeps its first 1997 and three dots`() {
        val cut = "a".repeat(2001).cutStateValue()
        assertEquals(2000, cut.length)
        assertEquals("a".repeat(1997) + "...", cut)
        assertEquals("a".repeat(2000), "a".repeat(2000).cutStateValue())
    }

    @Test
    fun `truncation keeps surrogate pairs intact`() {
        val text = "a".repeat(1996) + "😀" + "b".repeat(10)
        assertEquals("a".repeat(1996) + "...", text.cutStateValue())
    }

    @Test
    fun `values equal after truncation compare equal`() {
        val base = "x".repeat(1997)
        assertEquals((base + "1111").cutStateValue(), (base + "2222").cutStateValue())
    }

    @Test
    fun `a key over 1000 characters keeps its first 997 and three dots`() {
        assertEquals("k".repeat(997) + "...", "k".repeat(1001).cutStateKey())
    }

    @Test
    fun `state names allow 1 to 100 lowercase alphanumerics and hyphens`() {
        assertTrue("screen-automatic".isValidStateName())
        assertTrue("a".repeat(100).isValidStateName())
        assertFalse("".isValidStateName())
        assertFalse("a".repeat(101).isValidStateName())
        assertFalse("Network".isValidStateName())
        assertFalse("net.work".isValidStateName())
        assertFalse("net_work".isValidStateName())
    }

    @Test
    fun `reserved keys are under either stem or either stem alone`() {
        listOf(
            "emb.app.state.seq",
            "emb.app.state.",
            "emb.app.state",
            "emb.state.network",
            "emb.state.",
            "emb.state",
        ).forEach { assertTrue(it, it.isReservedStateKey()) }
        listOf("emb.statefoo", "emb.app", "smoothness.dropped_frames", "emb.type").forEach {
            assertFalse(it, it.isReservedStateKey())
        }
    }
}
