@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.otel.export.ExternalExportDispatcher
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.otel.state.LogMark
import io.embrace.android.embracesdk.internal.otel.state.OtelStateSupport
import io.embrace.android.embracesdk.internal.otel.state.contextForSdkLog
import io.embrace.android.embracesdk.internal.otel.state.contextWith
import io.embrace.android.embracesdk.internal.otel.state.logMark
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.state.DeadProcessState
import io.embrace.android.embracesdk.internal.state.StateDeclaration
import io.embrace.android.embracesdk.internal.state.StateRecorder
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateUpdate
import io.embrace.android.embracesdk.internal.state.StateValue
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.opentelemetry.kotlin.context.currentContext
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.semconv.LogAttributes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class EmbraceLogRecordProcessorTest {

    private lateinit var logRecordExporter: FakeLogRecordExporter
    private lateinit var processor: EmbraceLogRecordProcessor

    @Before
    fun setup() {
        logRecordExporter = FakeLogRecordExporter()
        processor = EmbraceLogRecordProcessor(
            uuidSource = TestUuidSource(),
            metadataProvider = { METADATA },
            logRecordExporter = logRecordExporter,
            nowNanos = { OBSERVED_NANOS },
        )
    }

    @Test
    fun `onEmit() should call export() on the LogRecordExporter`() {
        val readWriteLogRecord = FakeReadWriteLogRecord()
        processor.onEmit(readWriteLogRecord)

        val logRecordData = logRecordExporter.exportedLogs.single()
        assertEquals(readWriteLogRecord, logRecordData)
    }

    @Test
    fun `expected attributes added to every non-private log record`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute("custom", "attr")
        }
        processor.onEmit(log)

        with(log.attributes) {
            assertEquals("attr", get("custom"))
            assertNotNull(get(LogAttributes.LOG_RECORD_UID))
            assertEquals("foo", get(SESSION_ATTRIBUTE_NAME))
            assertEquals(EXPERIMENT_RECORDS, get(EmbCommonAttributes.EMB_EXPERIMENTS))
        }
    }

    @Test
    fun `experiment records are not stamped on private logs`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(PrivateSpan.key, PrivateSpan.value)
        }
        processor.onEmit(log)

        assertFalse(log.attributes.containsKey(EmbCommonAttributes.EMB_EXPERIMENTS))
    }

    @Test
    fun `an experiment records attribute value on logs that are not native crashes is erased if set`() {
        val noExperimentsProcessor = EmbraceLogRecordProcessor(
            uuidSource = TestUuidSource(),
            metadataProvider = { METADATA - EmbCommonAttributes.EMB_EXPERIMENTS },
            logRecordExporter = logRecordExporter,
            nowNanos = { OBSERVED_NANOS },
        )
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbCommonAttributes.EMB_EXPERIMENTS, "spoofed")
        }
        noExperimentsProcessor.onEmit(log)

        assertEquals("", log.attributes[EmbCommonAttributes.EMB_EXPERIMENTS])
    }

    @Test
    fun `a pre-set experiment records value is preserved native crash log`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbType.System.NativeCrash.key, EmbType.System.NativeCrash.value)
            setStringAttribute(EmbCommonAttributes.EMB_EXPERIMENTS, DEAD_PROCESS_EXPERIMENT_RECORDS)
        }
        processor.onEmit(log)

        assertEquals(DEAD_PROCESS_EXPERIMENT_RECORDS, log.attributes[EmbCommonAttributes.EMB_EXPERIMENTS])
    }

    @Test
    fun `existing log id not overridden`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(LogAttributes.LOG_RECORD_UID, "foo")
        }
        processor.onEmit(log)

        assertEquals("foo", log.attributes[LogAttributes.LOG_RECORD_UID])
    }

    @Test
    fun `a session part set by the instrumentation is not replaced by the metadata`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbSessionAttributes.EMB_SESSION_PART_ID, "crashed-session-part")
        }
        processor.onEmit(log)

        with(log.attributes) {
            assertEquals("crashed-session-part", get(EmbSessionAttributes.EMB_SESSION_PART_ID))
            // the rest of the metadata is still added
            assertEquals("foo", get(SESSION_ATTRIBUTE_NAME))
            assertNotNull(get(LogAttributes.LOG_RECORD_UID))
        }
    }

    @Test
    fun `a blank session part set by the instrumentation is not replaced by the metadata`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbSessionAttributes.EMB_SESSION_PART_ID, "")
        }
        processor.onEmit(log)

        with(log.attributes) {
            assertEquals("", get(EmbSessionAttributes.EMB_SESSION_PART_ID))
            assertEquals("foo", get(SESSION_ATTRIBUTE_NAME))
            assertNotNull(get(LogAttributes.LOG_RECORD_UID))
        }
    }

    @Test
    fun `metadata is added to a log record that sets none of it`() {
        val log = FakeReadWriteLogRecord()
        processor.onEmit(log)

        with(log.attributes) {
            assertEquals("foo", get(SESSION_ATTRIBUTE_NAME))
            assertEquals("my-session-part", get(EmbSessionAttributes.EMB_SESSION_PART_ID))
        }
    }

    @Test
    fun `no metadata is added to a native crash, as it describes a process that has died`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbType.System.NativeCrash.key, EmbType.System.NativeCrash.value)
            setStringAttribute(EmbSessionAttributes.EMB_SESSION_PART_ID, "crashed-session-part")
        }
        processor.onEmit(log)

        with(log.attributes) {
            assertEquals("crashed-session-part", get(EmbSessionAttributes.EMB_SESSION_PART_ID))
            assertFalse(containsKey(SESSION_ATTRIBUTE_NAME))
            assertFalse(containsKey(EmbCommonAttributes.EMB_EXPERIMENTS))
            // the log ID is still stamped on it
            assertNotNull(get(LogAttributes.LOG_RECORD_UID))
        }
    }

    @Test
    fun `metadata is added to a log record of another type`() {
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbType.System.Exit.key, EmbType.System.Exit.value)
        }
        processor.onEmit(log)

        assertEquals("foo", log.attributes[SESSION_ATTRIBUTE_NAME])
    }

    @Test
    fun `onEmit() exports before returning, so a crash log reaches the sink before the process dies`() {
        val log = FakeReadWriteLogRecord()

        processor.onEmit(log)

        // no drain and no waiting: crash teardown persists the payload on the crashing thread
        // straight after the log is emitted, so anything not yet in the sink is lost
        assertEquals(log, logRecordExporter.exportedLogs.single())
    }

    @Test
    fun `forceFlush() flushes the exporter, which is what drains export dispatched off-thread`() {
        val result = runBlocking { processor.forceFlush() }

        assertEquals(OperationResultCode.Success, result)
        assertEquals(1, logRecordExporter.forceFlushCount)
    }

    @Test
    fun `onEmit stamps the recorder's current snapshot and adds nothing while no state has a value`() {
        val sink = LogSinkImpl(FakeErrorHandler())
        val recorder = StateRecorder(FakeClock(), FakeInternalTelemetryService())
        val stamping = stampingProcessor(sink, recorder)

        stamping.onEmit(FakeReadWriteLogRecord(body = "before"))
        val network = StateDeclaration("network", 100)
        recorder.onDeclaration(network)
        recorder.onUpdate(StateUpdate(network, StateValue.of("wifi"), 0L))
        val after = FakeReadWriteLogRecord(body = "after")
        stamping.onEmit(after)

        val (first, second) = sink.flushBatch()
        assertTrue(checkNotNull(first.attributes).none { checkNotNull(it.key).startsWith("emb.app.state.") })
        val stamp = checkNotNull(second.attributes).filter { checkNotNull(it.key).startsWith("emb.app.state.") }
        assertEquals(
            listOf("emb.app.state.packed" to "network=wifi", "emb.app.state.seq" to "1"),
            stamp.map {
                it.key to it.data
            },
        )

        // the packed form is for the SDK's own copy alone: the record itself is given a value for each state
        assertNull(after.attributes["emb.app.state.packed"])
        assertEquals("wifi", after.attributes["emb.app.state.value.network"])
        assertEquals(1L, after.attributes["emb.app.state.seq"])
    }

    @Test
    fun `dead process state is used only for the record it was passed with, even if export fails`() {
        val recorder = StateRecorder(FakeClock(), FakeInternalTelemetryService())
        val network = StateDeclaration("network", 100)
        recorder.onDeclaration(network)
        recorder.onUpdate(StateUpdate(network, StateValue.of("this-process"), 0L))
        val delegate = LogSinkImpl(FakeErrorHandler())
        var failNext = true
        val sink = object : LogSink by delegate {
            override fun storeLogs(logs: List<Log>): StoreDataResult {
                if (failNext) {
                    failNext = false
                    error("store failed")
                }
                return delegate.storeLogs(logs)
            }
        }
        val stamping = stampingProcessor(sink, recorder)
        val dead =
            DeadProcessState(StateSnapshot.of(7, listOf("network"), listOf(StateValue.of("dead-process"))), setOf("network"))
        val crash = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbType.System.NativeCrash.key, EmbType.System.NativeCrash.value)
        }

        // the crash's log cannot be stored, and the failure reaches the caller
        assertThrows(IllegalStateException::class.java) {
            stamping.onEmit(crash, contextWith(LogMark(1L, timeGiven = true, deadProcessState = dead)))
        }
        assertEquals("dead-process", crash.attributes["emb.app.state.value.network"])

        // a second crash log, with nothing known of its process, carries no state, and an ordinary log carries this process's
        val unknown = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbType.System.NativeCrash.key, EmbType.System.NativeCrash.value)
        }
        stamping.onEmit(unknown, contextWith(LogMark(2L, timeGiven = true, aboutEarlierProcess = true)))
        stamping.onEmit(FakeReadWriteLogRecord(body = "own"))
        val (crashCopy, ownCopy) = delegate.flushBatch()
        assertTrue(checkNotNull(crashCopy.attributes).none { checkNotNull(it.key).startsWith("emb.app.state.") })
        assertEquals("2", crashCopy.attributes?.single { it.key == "emb.observed_time_unix_nano" }?.data)
        assertEquals("network=this-process", ownCopy.attributes?.single { it.key == "emb.app.state.packed" }?.data)

        // stored, the same crash log carries the dead process's values and marks the state that may be stale
        stamping.onEmit(crash, contextWith(LogMark(3L, timeGiven = true, deadProcessState = dead)))
        val stored = checkNotNull(delegate.flushBatch().single().attributes).associate { it.key to it.data }
        assertEquals("network=dead-process", stored["emb.app.state.packed"])
        assertEquals("7", stored["emb.app.state.seq"])
        assertEquals("true", stored["emb.app.state.stale.network"])
        assertEquals(true, crash.attributes["emb.app.state.stale.network"])
    }

    @Test
    fun `stateFor goes by LogMark aboutEarlierProcess and ignores the record's emb type`() {
        val recorder = StateRecorder(FakeClock(), FakeInternalTelemetryService())
        val network = StateDeclaration("network", 100)
        recorder.onDeclaration(network)
        recorder.onUpdate(StateUpdate(network, StateValue.of("this-process"), 0L))
        val sink = LogSinkImpl(FakeErrorHandler())
        val stamping = stampingProcessor(sink, recorder)
        val types = listOf(EmbType.System.NativeCrash, EmbType.System.Exit)
        val typed = { type: EmbType -> FakeReadWriteLogRecord().apply { setStringAttribute(type.key, type.value) } }

        // a record of either type that the SDK did not mark is given the running process's values like any other
        val claimed = types.map(typed)
        claimed.forEach { stamping.onEmit(it) }
        claimed.forEach { assertEquals("this-process", it.attributes["emb.app.state.value.network"]) }
        sink.flushBatch().forEach { copy ->
            assertEquals("network=this-process", copy.attributes?.single { it.key == "emb.app.state.packed" }?.data)
        }

        // marked by the SDK as about an earlier process, with nothing known of that process, it carries no state at all
        val marked = types.map(typed)
        val mark =
            contextForSdkLog(observedTimeNanos = 1L, timeGiven = false, deadProcessState = null, aboutEarlierProcess = true)
        marked.forEach { stamping.onEmit(it, mark) }
        marked.forEach { record -> assertTrue(record.attributes.keys.none { it.startsWith("emb.app.state.") }) }
        sink.flushBatch().forEach { copy ->
            assertTrue(checkNotNull(copy.attributes).none { checkNotNull(it.key).startsWith("emb.app.state.") })
        }

        // and so does a record of an ordinary type that is marked that way
        val ordinary = FakeReadWriteLogRecord(body = "ordinary")
        stamping.onEmit(ordinary, mark)
        assertTrue(ordinary.attributes.keys.none { it.startsWith("emb.app.state.") })
    }

    @Test
    fun `a DeadProcessState with an empty snapshot adds no state keys to the record or the payload copy`() {
        val recorder = StateRecorder(FakeClock(), FakeInternalTelemetryService())
        val network = StateDeclaration("network", 100)
        recorder.onDeclaration(network)
        recorder.onUpdate(StateUpdate(network, StateValue.of("this-process"), 0L))
        val sink = LogSinkImpl(FakeErrorHandler())
        val stamping = stampingProcessor(sink, recorder)

        // nothing was ever listed for the earlier process, or a number is known for it and no value
        val known = listOf(
            DeadProcessState(StateSnapshot.EMPTY, emptySet()),
            DeadProcessState(StateSnapshot.of(4, emptyList(), emptyList()), setOf("network")),
        )
        known.forEach { dead ->
            val crash = FakeReadWriteLogRecord().apply {
                setStringAttribute(EmbType.System.NativeCrash.key, EmbType.System.NativeCrash.value)
            }
            stamping.onEmit(crash, contextWith(LogMark(1L, timeGiven = true, deadProcessState = dead)))
            assertTrue(crash.attributes.keys.none { it.startsWith("emb.app.state.") })
        }
        sink.flushBatch().forEach { copy ->
            assertTrue(checkNotNull(copy.attributes).none { checkNotNull(it.key).startsWith("emb.app.state.") })
        }
    }

    @Test
    fun `state attributes are appended to the record in the order seq, stale flags, values, each type before its value`() {
        val sink = LogSinkImpl(FakeErrorHandler())
        val stamping = stampingProcessor(sink, StateRecorder(FakeClock(), FakeInternalTelemetryService()))
        val dead = DeadProcessState(
            StateSnapshot.of(7, listOf("network", "power"), listOf(StateValue.of("wifi"), StateValue.of("low", true))),
            setOf("power"),
        )
        val crash = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbType.System.NativeCrash.key, EmbType.System.NativeCrash.value)
            setStringAttribute("own", "x")
        }
        stamping.onEmit(crash, contextWith(LogMark(1L, timeGiven = true, deadProcessState = dead)))

        val keys = crash.attributes.keys.toList()
        val expectedTail = listOf(
            "emb.app.state.seq",
            "emb.app.state.stale.power",
            "emb.app.state.value.network",
            "emb.app.state.value_type.power",
            "emb.app.state.value.power",
        )
        assertEquals(expectedTail, keys.takeLast(expectedTail.size))
        assertTrue(keys.indexOf("own") < keys.indexOf("emb.app.state.seq"))
    }

    @Test
    fun `private logs and records without the SDK's mark are stamped too, and only the latter get the emit time`() {
        val sink = LogSinkImpl(FakeErrorHandler())
        val recorder = StateRecorder(FakeClock(), FakeInternalTelemetryService())
        val network = StateDeclaration("network", 100)
        recorder.onDeclaration(network)
        recorder.onUpdate(StateUpdate(network, StateValue.of("wifi"), 0L))
        val stamping = stampingProcessor(sink, recorder)

        val private = FakeReadWriteLogRecord(body = "private", timestamp = 5L).apply {
            setStringAttribute(PrivateSpan.key, PrivateSpan.value)
        }
        stamping.onEmit(private, contextForSdkLog(observedTimeNanos = 5L, timeGiven = false, deadProcessState = null))
        val fromTheApp = FakeReadWriteLogRecord(body = "app", timestamp = 5L).apply {
            setStringAttribute("emb.observed_time_unix_nano", "set-by-the-app")
        }
        stamping.onEmit(fromTheApp)
        val untimed = FakeReadWriteLogRecord(body = "untimed")
        stamping.onEmit(untimed)

        val copies = sink.flushBatch().map { log -> checkNotNull(log.attributes).associate { it.key to it.data } }
        copies.forEach { assertEquals("network=wifi", it["emb.app.state.packed"]) }
        val (privateCopy, appCopy, untimedCopy) = copies
        assertNull(privateCopy["emb.observed_time_unix_nano"])
        assertEquals("99", appCopy["emb.observed_time_unix_nano"])
        assertNull(untimedCopy["emb.observed_time_unix_nano"])

        // the record itself keeps what the app wrote under that key
        assertEquals("set-by-the-app", fromTheApp.attributes["emb.observed_time_unix_nano"])
    }

    @Test
    fun `keys under the state prefix set before onEmit are removed from the record and absent from the payload copy`() {
        val sink = LogSinkImpl(FakeErrorHandler())
        val recorder = StateRecorder(FakeClock(), FakeInternalTelemetryService())
        val stamping = stampingProcessor(sink, recorder)
        val forge: FakeReadWriteLogRecord.() -> Unit = {
            setStringAttribute("emb.app.state.packed", "forged")
            setStringAttribute("emb.app.state.seq", "forged")
            setStringAttribute("emb.app.state.value.network", "forged")
            setStringAttribute("emb.app.state.mine", "forged")
            setStringAttribute("emb.state.mine", "kept")
            setStringAttribute("own", "kept")
        }

        // with no state to write, what the app set is taken off and nothing takes its place
        val before = FakeReadWriteLogRecord(body = "before").apply(forge)
        stamping.onEmit(before)
        assertEquals(setOf("emb.state.mine", "own", LogAttributes.LOG_RECORD_UID), before.attributes.keys)

        // seq and value.network are set again by the processor, so they move to the end of the attribute list
        val network = StateDeclaration("network", 100)
        recorder.onDeclaration(network)
        recorder.onUpdate(StateUpdate(network, StateValue.of("wifi"), 0L))
        val after = FakeReadWriteLogRecord(body = "after").apply(forge)
        stamping.onEmit(after)
        assertEquals(
            listOf("emb.state.mine", "own", LogAttributes.LOG_RECORD_UID, "emb.app.state.seq", "emb.app.state.value.network"),
            after.attributes.keys.toList(),
        )
        assertEquals(1L, after.attributes["emb.app.state.seq"])
        assertEquals("wifi", after.attributes["emb.app.state.value.network"])

        val copies = sink.flushBatch().map { log -> checkNotNull(log.attributes).associate { it.key to it.data } }
        val (firstCopy, secondCopy) = copies
        assertTrue(firstCopy.keys.none { checkNotNull(it).startsWith("emb.app.state.") })
        assertEquals("kept", firstCopy["emb.state.mine"])
        assertEquals(
            mapOf("emb.app.state.packed" to "network=wifi", "emb.app.state.seq" to "1"),
            secondCopy.filterKeys { checkNotNull(it).startsWith("emb.app.state.") },
        )
    }

    @Test
    fun `onEmit sets the per-state attributes when storeLogs returns FAILURE, and nothing once export is disabled`() {
        val recorder = StateRecorder(FakeClock(), FakeInternalTelemetryService())
        val network = StateDeclaration("network", 100)
        recorder.onDeclaration(network)
        recorder.onUpdate(StateUpdate(network, StateValue.of("wifi"), 0L))
        val delegate = LogSinkImpl(FakeErrorHandler())
        val failing = object : LogSink by delegate {
            override fun storeLogs(logs: List<Log>): StoreDataResult = StoreDataResult.FAILURE
        }
        val forge: FakeReadWriteLogRecord.() -> Unit = { setStringAttribute("emb.app.state.mine", "forged") }

        // the sink reports that it could not store the copy
        val notStored = FakeReadWriteLogRecord(body = "not-stored").apply(forge)
        stampingProcessor(failing, recorder).onEmit(notStored)

        assertEquals("wifi", notStored.attributes["emb.app.state.value.network"])
        assertEquals(1L, notStored.attributes["emb.app.state.seq"])
        assertFalse("emb.app.state.mine" in notStored.attributes)
        assertFalse("emb.app.state.packed" in notStored.attributes)

        // export has been switched off: nothing is offered to the sink, and no receiver of the app's is handed the record
        val skipped = FakeReadWriteLogRecord(body = "skipped").apply(forge)
        stampingProcessor(delegate, recorder, exportCheck = { false }).onEmit(skipped)
        assertEquals(setOf("emb.app.state.mine", LogAttributes.LOG_RECORD_UID), skipped.attributes.keys)
        assertEquals(0, delegate.storedLogCount())
    }

    @Test
    fun `ordinary SDK logs share one context while nothing is attached to the current one`() {
        val first = contextForSdkLog(observedTimeNanos = 1L, timeGiven = false, deadProcessState = null)
        val second = contextForSdkLog(observedTimeNanos = 2L, timeGiven = false, deadProcessState = null)
        assertSame(first, second)
        assertEquals(false, first.logMark()?.timeGiven)

        val timed = contextForSdkLog(observedTimeNanos = 3L, timeGiven = true, deadProcessState = null)
        assertEquals(3L, timed.logMark()?.observedTimeNanos)
        assertTrue(checkNotNull(timed.logMark()).timeGiven)
        assertFalse(checkNotNull(timed.logMark()).aboutEarlierProcess)

        // a log about an earlier process gets a mark of its own, whether or not that process's state is known
        val earlier =
            contextForSdkLog(observedTimeNanos = 4L, timeGiven = false, deadProcessState = null, aboutEarlierProcess = true)
        assertTrue(checkNotNull(earlier.logMark()).aboutEarlierProcess)
        val dead = DeadProcessState(StateSnapshot.EMPTY, emptySet())
        assertTrue(checkNotNull(contextForSdkLog(5L, timeGiven = false, deadProcessState = dead).logMark()).aboutEarlierProcess)
    }

    private fun stampingProcessor(
        sink: LogSink,
        recorder: StateRecorder,
        exportCheck: () -> Boolean = { true },
    ): EmbraceLogRecordProcessor {
        val errorHandler = FakeErrorHandler()
        val external = ExternalOtelConfig().apply { addLogExporter(FakeLogRecordExporter()) }
        return EmbraceLogRecordProcessor(
            uuidSource = TestUuidSource(),
            metadataProvider = { emptyMap() },
            logRecordExporter = DefaultLogRecordExporter(
                logSink = sink,
                externalExporters = emptyList(),
                exportCheck = exportCheck,
                externalExportDispatcher = ExternalExportDispatcher(errorHandler) { Dispatchers.Unconfined },
            ),
            nowNanos = { 99L },
            stateSupport = OtelStateSupport(recorder, external, null),
        )
    }

    private fun EmbraceLogRecordProcessor.onEmit(log: FakeReadWriteLogRecord) =
        onEmit(log, currentContext())

    private companion object {
        const val SESSION_ATTRIBUTE_NAME = "session-attr"
        const val OBSERVED_NANOS = 42_000_000L
        const val EXPERIMENT_RECORDS = "e:checkout-flow:variant-a:1000;f:dark-mode::2000"
        const val DEAD_PROCESS_EXPERIMENT_RECORDS = "e:dead-exp:variant-z:500"
        val METADATA = mapOf(
            SESSION_ATTRIBUTE_NAME to "foo",
            EmbSessionAttributes.EMB_SESSION_PART_ID to "my-session-part",
            EmbCommonAttributes.EMB_EXPERIMENTS to EXPERIMENT_RECORDS,
        )
    }
}
