package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.internal.payload.Attribute
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.state.DeadProcessStamp
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.StateCounter
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.opentelemetry.kotlin.context.rootContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

internal class LogStampingTest {

    private lateinit var recorder: StateRecorder
    private lateinit var stamping: LogStamping

    @Before
    fun setUp() {
        val clock = FakeClock(1000)
        recorder = StateRecorder(clock, StateCounter { })
        val network = StateDeclaration("network", 100, emptyList())
        recorder.onDeclaration(network)
        recorder.onUpdate(StateUpdate(network, StateValue.of("wifi"), clock.now()))
        stamping = LogStamping("sdk", clock, StateOtel(recorder, verbose = false, logReceivers = true, spanReceivers = false))
    }

    private fun embraceCopy(log: FakeReadWriteLogRecord, prepared: LogStamping.Prepared): Log =
        stamping.embraceCopy(Log(attributes = log.attributes.map { Attribute(it.key, it.value.toString()) }), prepared)

    @Test
    fun `the values of a process that died reach only the log they were handed with`() {
        val dead = DeadProcessStamp(listOf("network" to StateValue.of("none")), 7, setOf("network"))
        val crashLog = FakeReadWriteLogRecord()
        val crashPrepared = checkNotNull(
            stamping.prepare(crashLog, rootContext().set(StateOtel.DEAD_STAMP_KEY, dead), skipCurrentProcess = true, exitRecord = false),
        )
        val crashCopy = embraceCopy(crashLog, crashPrepared)
        assertEquals("network=none", crashCopy.attributes?.single { it.key == StateAttributes.PACKED }?.data)
        assertEquals("true", crashCopy.attributes?.single { it.key == StateAttributes.STALE_PREFIX + "network" }?.data)

        // a later log about the dead process handed no stamp, as when sending the crash failed, carries nothing
        val unstamped = FakeReadWriteLogRecord()
        val unstampedPrepared =
            checkNotNull(stamping.prepare(unstamped, rootContext(), skipCurrentProcess = true, exitRecord = false))
        assertNull(embraceCopy(unstamped, unstampedPrepared).attributes?.firstOrNull { it.key == StateAttributes.PACKED })

        // and a log of the new process carries the new process's values
        val current = FakeReadWriteLogRecord()
        val currentPrepared =
            checkNotNull(stamping.prepare(current, rootContext(), skipCurrentProcess = false, exitRecord = false))
        assertEquals(
            "network=wifi",
            embraceCopy(current, currentPrepared).attributes?.single {
                it.key == StateAttributes.PACKED
            }?.data,
        )
    }

    @Test
    fun `an exit record carries no state`() {
        val exit = FakeReadWriteLogRecord()
        val prepared =
            checkNotNull(stamping.prepare(exit, rootContext(), skipCurrentProcess = false, exitRecord = true))
        assertNull(embraceCopy(exit, prepared).attributes?.firstOrNull { it.key == StateAttributes.PACKED })
        stamping.applyToRecord(exit, prepared)
        assertNull(exit.attributes[StateAttributes.VALUE_PREFIX + "network"])
    }
}
