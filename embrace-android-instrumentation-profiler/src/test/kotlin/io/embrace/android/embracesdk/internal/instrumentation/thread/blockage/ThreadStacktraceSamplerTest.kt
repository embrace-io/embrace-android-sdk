package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.fakes.FakeClock
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class ThreadStacktraceSamplerTest {

    private val sampleLimit = 100
    private lateinit var clock: FakeClock
    private lateinit var sampler: ThreadStacktraceSampler

    @Before
    fun setUp() {
        clock = FakeClock()
        sampler = ThreadStacktraceSampler(
            clock,
            Thread.currentThread(),
            sampleLimit,
            200,
        )
    }

    @Test
    fun `test sample max limit`() {
        val metadata = List(1050) { sampler.captureSample() }.filterNotNull()
        assertEquals(List(1000) { it < sampleLimit }, metadata.map { it.sample != null })
    }

    @Test
    fun `test sample overhead`() {
        var now = 1000L
        val sampler = ThreadStacktraceSampler(
            { now.also { now += 5 } },
            Thread.currentThread(),
            sampleLimit,
            200,
        )
        val metadata = checkNotNull(sampler.captureSample())
        assertEquals(1000L, metadata.sampleTimeMs)
        assertEquals(5L, metadata.sampleOverheadMs)
    }
}
