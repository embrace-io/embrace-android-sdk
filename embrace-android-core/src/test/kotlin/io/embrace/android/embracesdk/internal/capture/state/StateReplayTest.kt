package io.embrace.android.embracesdk.internal.capture.state

import io.embrace.android.embracesdk.concurrency.BlockingScheduledExecutorService
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalAttribute
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalRecord
import io.embrace.android.embracesdk.internal.session.persistence.journal.JournalValue
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.worker.BackgroundWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class StateReplayTest {

    private lateinit var executor: BlockingScheduledExecutorService
    private lateinit var telemetry: FakeInternalTelemetryService
    private lateinit var errorHandler: FakeErrorHandler
    private val emitted = mutableListOf<StateEventRecord>()
    private var failNext = false

    private val snapshot = StateSnapshot.of(42, listOf("network", "screen"), listOf("none", "Init"), listOf(false, true))

    @Before
    fun setUp() {
        executor = BlockingScheduledExecutorService(blockingMode = true)
        telemetry = FakeInternalTelemetryService()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        emitted.clear()
    }

    @Test
    fun `an event is emitted on its worker only once its record has been appended`() {
        val replay = replay(verbose = false)
        val pending = checkNotNull(replay.changeEvent(change(42), snapshot, JournalValue("network", "wifi", false)))
        assertEquals(1, replay.waitingCount)
        executor.runCurrentlyBlocked()
        assertTrue(emitted.isEmpty())

        pending.onAppended()
        assertTrue(emitted.isEmpty())
        executor.runCurrentlyBlocked()
        val event = emitted.single()
        assertEquals("emb.app.state.change", event.eventName)
        assertEquals(1000L, event.timeMs)
        assertEquals(42L, event.seq)
        val attrs = event.stringAttributes.toMap()
        assertEquals("state", attrs["emb.type"])
        assertEquals("network", attrs["emb.app.state.name"])
        assertEquals("none", attrs["emb.app.state.new_value"])
        assertEquals("wifi", attrs["emb.app.state.previous_value"])
        assertEquals("process", attrs["emb.entity.type"])
        assertEquals("proc-id", attrs["emb.entity.id"])
        assertNull(attrs["emb.app.state.value.network"])
        assertEquals(0, replay.waitingCount)
    }

    @Test
    fun `a verbose change event carries every state's value after it, and the SDK's attributes win over the change's own`() {
        val replay = replay(verbose = true)
        val record = change(42, attributes = listOf(JournalAttribute("emb.entity.type", "spoof")))
        replay.changeEvent(record, snapshot, null)?.onAppended()
        executor.runCurrentlyBlocked()
        val attrs = emitted.single().stringAttributes
        assertEquals("none", attrs.toMap()["emb.app.state.value.network"])
        assertEquals("system", attrs.toMap()["emb.app.state.value_type.screen"])
        assertEquals("process", attrs.last { it.first == "emb.entity.type" }.second)
        assertTrue(attrs.none { it.first == "emb.app.state.previous_value" })
    }

    @Test
    fun `a record that is not appended makes no event and frees its place`() {
        val replay = replay(verbose = false)
        replay.changeEvent(change(42), snapshot, null)?.onDropped()
        executor.runCurrentlyBlocked()
        assertTrue(emitted.isEmpty())
        assertEquals(0, replay.waitingCount)
        assertTrue(telemetry.appliedLimits.isEmpty())
    }

    @Test
    fun `a change event is dropped when the queue is at its limit, while a snapshot event is always kept`() {
        val replay = replay(verbose = false, maxWaiting = 2)
        assertNotNull(replay.changeEvent(change(1), snapshot, null))
        assertNotNull(replay.changeEvent(change(2), snapshot, null))
        assertNull(replay.changeEvent(change(3), snapshot, null))
        assertNotNull(replay.snapshotEvent(500, snapshot))
        assertEquals(3, replay.waitingCount)
    }

    @Test
    fun `an event that fails to emit is counted and tracked, and the next still goes`() {
        val replay = replay(verbose = false)
        failNext = true
        replay.changeEvent(change(1), snapshot, null)?.onAppended()
        replay.changeEvent(change(2), snapshot, null)?.onAppended()
        executor.runCurrentlyBlocked()
        assertEquals(listOf(2L), emitted.map { it.seq })
        assertEquals(listOf(StateRecorder.EVENT_LEFT_OUT), telemetry.appliedLimits.map { it.first })
        assertEquals(1, errorHandler.sdkErrorMessages.size)
    }

    @Test
    fun `a snapshot event holds each state's value as of the start of the part`() {
        replay(verbose = false).snapshotEvent(500, snapshot).onAppended()
        executor.runCurrentlyBlocked()
        val event = emitted.single()
        assertEquals("emb.app.state.snapshot", event.eventName)
        assertEquals(500L, event.timeMs)
        assertEquals(42L, event.seq)
        assertEquals("none", event.stringAttributes.toMap()["emb.app.state.value.network"])
    }

    private fun replay(verbose: Boolean, maxWaiting: Int = StateReplay.MAX_WAITING_EVENTS) = StateReplay(
        worker = BackgroundWorker(executor),
        emitter = {
            if (failNext) {
                failNext = false
                error("exporter failed")
            }
            emitted.add(it)
        },
        verbose = verbose,
        processIdentifier = { "proc-id" },
        clock = FakeClock(),
        errorHandler = errorHandler,
        telemetryService = telemetry,
        maxWaiting = maxWaiting,
    )

    private fun change(seq: Long, attributes: List<JournalAttribute> = emptyList()) =
        JournalRecord.Change(seq, 1000, "network", "none", false, attributes)
}
