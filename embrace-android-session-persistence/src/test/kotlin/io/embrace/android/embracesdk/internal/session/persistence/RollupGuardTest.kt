package io.embrace.android.embracesdk.internal.session.persistence

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class RollupGuardTest {

    private lateinit var guard: RollupGuard

    @Before
    fun setUp() {
        guard = RollupGuard(thresholdBytes = 80, minGrowthBytes = 20)
    }

    @Test
    fun `the first rollup is allowed once the threshold is passed`() {
        assertFalse(guard.allows(80))
        assertTrue(guard.allows(81))
    }

    @Test
    fun `a file that stayed large must grow before it is rolled up again`() {
        guard.onAttempt(90)
        assertFalse(guard.allows(109))
        assertTrue(guard.allows(110))
    }

    @Test
    fun `a file that shrank must pass the threshold before it is rolled up again`() {
        guard.onAttempt(10)
        assertFalse(guard.allows(80))
        assertTrue(guard.allows(81))
    }
}
