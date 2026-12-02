package io.embrace.android.embracesdk.internal.arch.datasource

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeInstrumentationArgs
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.TestState
import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.fakes.TestStateValue
import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.capture.StateDeclaration
import io.embrace.android.embracesdk.internal.state.capture.StateUpdate
import io.embrace.android.embracesdk.internal.state.recorder.StateRecorderImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread

internal class StateDataSourceRecorderTest {

    private lateinit var clock: FakeClock
    private lateinit var telemetry: FakeInternalTelemetryService
    private lateinit var args: FakeInstrumentationArgs
    private lateinit var recorder: StateRecorderImpl
    private lateinit var declarations: MutableList<StateDeclaration>
    private lateinit var updates: MutableList<StateUpdate>

    @Before
    fun setUp() {
        clock = FakeClock(NOW)
        telemetry = FakeInternalTelemetryService()
        args = FakeInstrumentationArgs(
            configService = FakeConfigService(stateCaptureV2Enabled = true),
            clock = clock,
            processStartTimeMs = PROCESS_START,
            telemetryService = telemetry,
            sessionPartIdSupplier = { "part-id" },
        )
        recorder = StateRecorderImpl(clock, telemetry, null, { "test-process" })
        declarations = Collections.synchronizedList(mutableListOf())
        updates = Collections.synchronizedList(mutableListOf())
        args.eventBus.addHandler(StateDeclaration.KEY) {
            declarations.add(it)
            recorder.onDeclaration(it)
        }
        args.eventBus.addHandler(StateUpdate.KEY) {
            updates.add(it)
            recorder.onUpdate(it)
        }
    }

    @Test
    fun `enabling capture twice declares the state once and emits its first value once`() {
        val dataSource = TestStateDataSource(args, limit = 250, keys = listOf("a", "emb.state.b"))
        dataSource.onDataCaptureEnabled()
        dataSource.onDataCaptureEnabled()

        val declaration = declarations.single()
        assertEquals("test", declaration.name)
        assertEquals(250, declaration.limit)
        assertEquals(listOf("a"), declaration.keys)
        assertNotNull(declaration.hostedReceiver)
        assertEquals(listOf("UNKNOWN"), updates.map { it.value })
        assertEquals(NOW, updates.single().timeMs)
        assertEquals(listOf(StateEntry("test", "UNKNOWN", false)), recorder.currentSnapshot().entries)
        assertEquals(emptyList<Any>(), telemetry.appliedLimits)
    }

    @Test
    fun `reporting through the recorder creates no span, ignores session boundaries and contributes no log attributes`() {
        val dataSource = TestStateDataSource(args)
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange("a", NOW)
        dataSource.onPreSessionEnd()
        dataSource.onPostSessionChange()
        dataSource.onStateChange("b", NOW)

        assertEquals(emptyList<Any>(), args.destination.createdStateTokens)
        assertEquals(emptyMap<String, Any>(), dataSource.currentStateAttributes())
        assertEquals(listOf("UNKNOWN", "a", "b"), updates.map { it.value })
    }

    @Test
    fun `a repeated value is suppressed, and values identical up to the truncation point count as one`() {
        val dataSource = TestStateDataSource(args)
        dataSource.onDataCaptureEnabled()
        val long = "x".repeat(2_500)
        dataSource.onStateChange(long + "1", NOW)
        dataSource.onStateChange(long + "2", NOW)
        dataSource.onStateChange(TestStateValue.SystemValue("x".repeat(1_997) + "..."), NOW)
        dataSource.onStateChange("same", NOW)
        dataSource.onStateChange("same", NOW)

        assertEquals(4, updates.size)
        assertEquals("x".repeat(1_997) + "...", updates[1].value)
        assertTrue(updates[2].generated)
        assertEquals(emptyList<Any>(), telemetry.appliedLimits)
    }

    @Test
    fun `a report before capture starts is discarded and counted`() {
        val dataSource = TestStateDataSource(args)
        dataSource.onStateChange("early", NOW)

        assertEquals(emptyList<StateUpdate>(), updates)
        assertEquals(listOf("state_undeclared_update"), telemetry.appliedLimits.map { it.first })
        assertSame(StateSnapshot.EMPTY, recorder.currentSnapshot())
    }

    @Test
    fun `out-of-range timestamps are rejected, but the same value with a valid timestamp is a change`() {
        val dataSource = TestStateDataSource(args)
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange("early", PROCESS_START - 1)
        dataSource.onStateChange("late", NOW + 1)
        dataSource.onStateChange("UNKNOWN", NOW + 1)
        dataSource.onStateChange("early", PROCESS_START)

        assertEquals(listOf("UNKNOWN", "early"), updates.map { it.value })
        assertEquals(List(3) { "state_change_time" }, telemetry.appliedLimits.map { it.first })
        assertEquals("early", dataSource.getCurrentStateValue())
    }

    @Test
    fun `drops a refused report carries still arrive and are held for a state with no value yet`() {
        val dataSource = TestStateDataSource(args)
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange("late", NOW + 1, droppedTransitions = 2)
        dataSource.onStateChange("UNKNOWN", NOW, droppedTransitions = 3)

        assertEquals(listOf(0, 2, 3), updates.map { it.drops })
        assertEquals(listOf("UNKNOWN", "UNKNOWN", "UNKNOWN"), updates.map { it.value })

        setUp()
        val empty = TestStateDataSource(args, defaultValue = "")
        empty.onDataCaptureEnabled()
        empty.onStateChange("late", NOW + 1, droppedTransitions = 4)
        empty.onStateChange("", NOW, droppedTransitions = 1)
        empty.onStateChange("first", NOW)

        assertEquals(1, declarations.size)
        assertEquals(listOf("first" to 5), updates.map { it.value to it.drops })
        assertEquals(
            listOf("state_hosted_value", "state_change_time", "state_hosted_value"),
            telemetry.appliedLimits.map { it.first },
        )
    }

    @Test
    fun `previous-value attributes are gathered only when a change is emitted and omitted when drops occurred`() {
        val dataSource = LeavingAttributesDataSource(args)
        dataSource.onDataCaptureEnabled()
        dataSource.onStateChange("a", NOW, transitionAttributes = mapOf("extra" to "1"))
        dataSource.onStateChange("a", NOW)
        dataSource.onStateChange("late", NOW + 1)
        dataSource.onStateChange("b", NOW, droppedTransitions = 1)
        dataSource.onStateChange("c", NOW)

        assertEquals(
            listOf(emptyMap(), mapOf("left" to "start", "extra" to "1"), emptyMap(), mapOf("left" to "b")),
            updates.map { it.attributes },
        )
        assertEquals(listOf("start", "a", "b"), dataSource.gathered)
    }

    @Test
    fun `a hosted report is judged by the data source, never generated, and its copy follows`() {
        val dataSource = TestStateDataSource(args)
        dataSource.onDataCaptureEnabled()
        val receiver = checkNotNull(recorder.declaration("test")?.hostedReceiver)
        receiver.report("Home", NOW - 10)
        receiver.report("Home", NOW)
        dataSource.onStateChange("UNKNOWN", NOW)

        assertEquals(listOf("UNKNOWN", "Home", "UNKNOWN"), updates.map { it.value })
        assertEquals(listOf(false, false, false), updates.map { it.generated })
        assertEquals(NOW - 10, updates[1].timeMs)
        assertEquals(emptyList<Any>(), telemetry.appliedLimits)
    }

    @Test
    fun `a hosted text the data source rejects is counted as a text failure even when its time is also invalid`() {
        val dataSource = TestStateDataSource(args)
        dataSource.onDataCaptureEnabled()
        val receiver = checkNotNull(recorder.declaration("test")?.hostedReceiver)
        receiver.report("", NOW)
        receiver.report(TestStateDataSource.REFUSED_HOSTED_TEXT, NOW)
        receiver.report(TestStateDataSource.REFUSED_HOSTED_TEXT, NOW + 1)
        receiver.report("", PROCESS_START - 1)
        receiver.report("Home", NOW + 1)

        assertEquals(listOf("UNKNOWN"), updates.map { it.value })
        assertEquals(
            listOf(
                "state_hosted_value",
                "state_hosted_value",
                "state_hosted_value",
                "state_hosted_value",
                "state_change_time",
            ),
            telemetry.appliedLimits.map { it.first },
        )
    }

    @Test
    fun `a state that takes no hosted report declares no receiver`() {
        TestStateDataSource(args, hostedValue = null).onDataCaptureEnabled()

        assertNull(declarations.single().hostedReceiver)
    }

    @Test
    fun `a state with an empty default is declared on the first report that carries text`() {
        val dataSource = TestStateDataSource(args, defaultValue = "")
        dataSource.onDataCaptureEnabled()

        assertEquals(emptyList<StateDeclaration>(), declarations)
        assertNull(recorder.declaration("test"))
        assertEquals(listOf("state_hosted_value"), telemetry.appliedLimits.map { it.first })

        clock.tick(5)
        dataSource.onStateChange("ready", NOW + 2)
        assertEquals("test", declarations.single().name)
        assertEquals(listOf("ready" to NOW + 2), updates.map { it.value to it.timeMs })
    }

    @Test
    fun `a state's first value carries no attributes, also when the state is declared late`() {
        val declaredLate = LeavingAttributesDataSource(args, defaultValue = "")
        declaredLate.onDataCaptureEnabled()
        clock.tick(5)
        declaredLate.onStateChange("first", NOW + 1, transitionAttributes = mapOf("extra" to "1"))
        declaredLate.onStateChange("second", NOW + 2, transitionAttributes = mapOf("extra" to "2"))

        assertEquals(listOf(emptyMap(), mapOf("left" to "first", "extra" to "2")), updates.map { it.attributes })
        assertEquals(listOf("first"), declaredLate.gathered)
    }

    @Test
    fun `reports from two threads leave the last value emitted as the one the data source holds`() {
        val dataSource = TestStateDataSource(args, limit = 100_000)
        dataSource.onDataCaptureEnabled()
        val start = CyclicBarrier(2)
        val threads = listOf("a", "b").map { prefix ->
            thread {
                start.await()
                repeat(2_000) { dataSource.onStateChange("$prefix-${it % 3}", NOW) }
            }
        }
        threads.forEach { it.join() }

        assertEquals(dataSource.getCurrentStateValue(), updates.last().value)
        assertEquals(dataSource.getCurrentStateValue(), recorder.currentSnapshot().entry("test")?.value)
        assertEquals(updates.size.toLong(), recorder.currentSnapshot().seq)
        assertEquals(emptyList<Any>(), telemetry.appliedLimits)
    }

    private class LeavingAttributesDataSource(
        args: InstrumentationArgs,
        defaultValue: String = "start",
    ) : StateDataSource<Any>(
        args = args,
        stateTypeFactory = ::TestState,
        defaultValue = defaultValue,
        stateKeys = listOf("left", "extra"),
    ) {
        val gathered = mutableListOf<String>()

        override fun outgoingValueAttributes(value: Any): Map<String, String> {
            gathered.add(value.toString())
            return mapOf("left" to value.toString())
        }
    }

    private companion object {
        const val NOW = 10_000L
        const val PROCESS_START = 5_000L
    }
}
