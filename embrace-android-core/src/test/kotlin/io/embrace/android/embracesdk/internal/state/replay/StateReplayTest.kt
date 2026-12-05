package io.embrace.android.embracesdk.internal.state.replay

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.internal.state.snapshot.StateSnapshot
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StateReplayTest {

    private val telemetry = FakeInternalTelemetryService()
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private val emitted = mutableListOf<Long>()

    @Test
    fun `events leave in order once their records are settled, and a dropped record's event never leaves`() {
        val replay = replay { emitted.add(it.seq) }
        val (first, second, third) = (1L..3L).map { replay.changeEvent(change(it), StateSnapshot.EMPTY, null) }
        listOf(first, second, third).forEach { assertTrue(replay.tell(it)) }

        second.settled(true)
        assertEquals(emptyList<Long>(), emitted)
        first.settled(true)
        third.settled(false)
        assertEquals(listOf(1L, 2L), emitted)
    }

    @Test
    fun `a full queue drops change events but never snapshot events`() {
        val replay = replay(maxWaiting = 2) { emitted.add(it.seq) }
        assertTrue(replay.tell(replay.changeEvent(change(1), StateSnapshot.EMPTY, null)))
        assertTrue(replay.tell(replay.changeEvent(change(2), StateSnapshot.EMPTY, null)))
        assertFalse(replay.tell(replay.changeEvent(change(3), StateSnapshot.EMPTY, null)))
        assertTrue(replay.tell(replay.snapshotEvent(3, 1_000, StateSnapshot.EMPTY)))
    }

    @Test
    fun `emit failure is counted and reported without blocking later events`() {
        val replay = replay { if (it.seq == 1L) error("emit") else emitted.add(it.seq) }
        val events = (1L..2L).map { replay.changeEvent(change(it), StateSnapshot.EMPTY, null) }
        events.forEach { replay.tell(it) }
        events.forEach { it.settled(true) }

        assertEquals(listOf(2L), emitted)
        assertEquals(listOf("state_change_event"), telemetry.appliedLimits.map { it.first })
        assertEquals(listOf("StateReplayEmitFail"), errorHandler.sdkErrorMessages.map { it.msg })
    }

    private fun replay(maxWaiting: Int = 1_000, emit: (StateEvent) -> Unit) = StateReplay(
        worker = BackgroundWorker(BlockingScheduledExecutorService(blockingMode = false)),
        emitter = StateEventEmitter { emit(it) },
        telemetryService = telemetry,
        errorHandler = errorHandler,
        maxWaiting = maxWaiting,
    )

    private fun change(seq: Long) = JournalRecord.Change(seq, 1_000 + seq, "network", StateValue("value-$seq", false), emptyMap())
}
