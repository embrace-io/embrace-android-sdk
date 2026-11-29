package io.embrace.android.embracesdk.benchmark

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import io.embrace.android.embracesdk.internal.capture.state.StateChangeLog
import io.embrace.android.embracesdk.internal.session.persistence.SessionPartDecoder
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalReadResult
import io.embrace.android.embracesdk.internal.clock.NormalizedIntervalClock
import io.embrace.android.embracesdk.internal.logging.ErrorHandlerImpl
import io.embrace.android.embracesdk.internal.logging.androidLogcat
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Allocations for reading a stored session part back for delivery, where every state changed [CHANGES_PER_STATE] times in
 * it. The new way decodes the part directory with its state journal and builds the change log from the journal; the old way
 * decodes the part directory, whose spans include one for each state. Both read the same ten-span session besides.
 */
@RunWith(Parameterized::class)
class StateReadBackBenchmarks(
    private val mode: String,
    private val stateCount: Int,
) {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    private val decoder = SessionPartDecoder(
        ErrorHandlerImpl(NormalizedIntervalClock()::now, ::androidLogcat),
        readStateJournal = { true },
    )
    private lateinit var fixture: StatePartFixture
    private lateinit var scratch: java.io.File

    @Before
    fun setup() {
        scratch = scratchDir("read-back")
        fixture = StatePartFixture(StateMode.valueOf(mode), stateCount, CHANGES_PER_STATE, scratch)
    }

    @After
    fun tearDown() {
        scratch.deleteRecursively()
    }

    @Test
    fun readPartBack() {
        var spanCount = 0
        benchmarkRule.measureRepeated {
            val source = runWithMeasurementDisabled { InMemorySessionPartSource(fixture.partFiles()) }
            val decoded = checkNotNull(decoder.decode(source))
            if (fixture.mode.isNew) {
                val journal = (decoded.stateJournal as JournalReadResult.Read).journal
                val partSpan = decoded.envelope.data?.spans.orEmpty().first { it.spanId == fixture.partSpan.spanId }
                assertNotNull(StateChangeLog.build(partSpan, journal))
            }
            spanCount = decoded.envelope.data?.spans.orEmpty().size
        }
        reportCheck("StateReadBack", "${mode}_${stateCount}_spans_read", spanCount.toLong())
    }

    companion object {
        private const val CHANGES_PER_STATE = 100

        @JvmStatic
        @Parameterized.Parameters(name = "{0}-{1}-states")
        fun parameters(): List<Array<Any>> = listOf("NEW", "OLD").flatMap { mode -> listOf(3, 10).map { arrayOf<Any>(mode, it) } }
    }
}
