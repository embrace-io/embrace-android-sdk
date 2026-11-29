package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.fakes.fakeOpenTelemetry
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.otel.export.immediateExportDispatcher
import io.embrace.android.embracesdk.internal.otel.logs.DefaultLogRecordExporter
import io.embrace.android.embracesdk.internal.otel.logs.EmbraceLogRecordProcessor
import io.embrace.android.embracesdk.internal.otel.logs.LogSink
import io.embrace.android.embracesdk.internal.otel.logs.LogSinkImpl
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.state.StateNames
import io.opentelemetry.kotlin.NoopOpenTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Runs on opentelemetry-kotlin's regular (pure Kotlin) implementation where an SDK is needed.
 */
internal class StateLogStampTest {

    private lateinit var state: StateFixture
    private lateinit var sink: LogSink
    private lateinit var externalExporter: FakeLogRecordExporter
    private val context = NoopOpenTelemetry.context.current()

    @Before
    fun setup() {
        state = StateFixture()
        sink = LogSinkImpl(FakeErrorHandler())
        externalExporter = FakeLogRecordExporter()
    }

    @Test
    fun `the stored copy carries the packed form and the number as text`() {
        state.set("screen", "Home")
        state.set("theme", "dark", system = true)

        emit(FakeReadWriteLogRecord())

        val stored = sink.logsForNextBatch().single()
        assertEquals("screen=Home;theme~dark", stored.value(StateNames.PACKED))
        assertEquals("2", stored.value(StateNames.SEQ))
        assertTrue(stored.attributes.orEmpty().none { it.key?.startsWith(StateNames.VALUE_PREFIX) == true })
    }

    @Test
    fun `the stored copy carries one packed attribute however many states have values`() {
        repeat(8) { state.set("state-$it", "value-$it") }

        emit(FakeReadWriteLogRecord())

        val stateKeys = sink.logsForNextBatch().single().attributes.orEmpty()
            .mapNotNull { it.key }
            .filter { it.startsWith(StateNames.STEM) }
        assertEquals(listOf(StateNames.PACKED, StateNames.SEQ), stateKeys.sorted())
    }

    @Test
    fun `with a log receiver the record gets each value, a marker for generated ones and the number as a long`() {
        state.set("screen", "Home")
        state.set("theme", "dark", system = true)

        val log = FakeReadWriteLogRecord()
        emit(log, appHasLogReceiver = true)

        val handed = externalExporter.exportedLogs.single().attributes
        assertEquals("Home", handed["${StateNames.VALUE_PREFIX}screen"])
        assertEquals("dark", handed["${StateNames.VALUE_PREFIX}theme"])
        assertEquals("system", handed["${StateNames.VALUE_TYPE_PREFIX}theme"])
        assertFalse(handed.containsKey("${StateNames.VALUE_TYPE_PREFIX}screen"))
        assertEquals(2L, handed[StateNames.SEQ])
    }

    @Test
    fun `the packed form never reaches the record`() {
        state.set("screen", "Home")

        val log = FakeReadWriteLogRecord()
        emit(log, appHasLogReceiver = true)

        assertFalse(log.attributes.containsKey(StateNames.PACKED))
        assertFalse(externalExporter.exportedLogs.single().attributes.containsKey(StateNames.PACKED))
    }

    @Test
    fun `without a log receiver the record gets no state but the stored copy still does`() {
        state.set("screen", "Home")

        val log = FakeReadWriteLogRecord()
        emit(log, appHasLogReceiver = false)

        assertTrue(log.attributes.keys.none { it.startsWith(StateNames.STEM) })
        assertTrue(externalExporter.exportedLogs.single().attributes.keys.none { it.startsWith(StateNames.STEM) })
        assertEquals("screen=Home", sink.logsForNextBatch().single().value(StateNames.PACKED))
    }

    @Test
    fun `the plain form goes on the record only after the stored copy is made`() {
        state.set("screen", "Home")
        val log = FakeReadWriteLogRecord()
        var recordHadValuesWhenStored: Boolean? = null
        val realSink = sink
        val observingSink = object : LogSink by realSink {
            override fun storeLogs(logs: List<Log>) = run {
                recordHadValuesWhenStored = log.attributes.keys.any { it.startsWith(StateNames.STEM) }
                realSink.storeLogs(logs)
            }
        }

        emit(log, appHasLogReceiver = true, logSink = observingSink)

        assertEquals(false, recordHadValuesWhenStored)
        assertTrue(log.attributes.containsKey("${StateNames.VALUE_PREFIX}screen"))
    }

    @Test
    fun `a log made before any state has a value gets no state`() {
        val log = FakeReadWriteLogRecord()
        emit(log, appHasLogReceiver = true)

        assertTrue(sink.logsForNextBatch().single().attributes.orEmpty().none { it.key?.startsWith(StateNames.STEM) == true })
        assertTrue(log.attributes.keys.none { it.startsWith(StateNames.STEM) })
    }

    @Test
    fun `a record that already has the packed form is left alone`() {
        state.set("screen", "Home")
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(StateNames.PACKED, "other=value")
        }

        emit(log, appHasLogReceiver = true)

        val stored = sink.logsForNextBatch().single()
        assertEquals("other=value", stored.value(StateNames.PACKED))
        assertNull(stored.value(StateNames.SEQ))
        assertFalse(log.attributes.containsKey("${StateNames.VALUE_PREFIX}screen"))
        assertFalse(log.attributes.containsKey(StateNames.SEQ))
    }

    @Test
    fun `a record that already has a number is left alone and stored with that number once`() {
        state.set("screen", "Home")
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(StateNames.SEQ, "app-value")
        }

        emit(log, appHasLogReceiver = true)

        val stored = sink.logsForNextBatch().single()
        assertEquals(1, stored.attributes.orEmpty().count { it.key == StateNames.SEQ })
        assertEquals("app-value", stored.value(StateNames.SEQ))
        assertNull(stored.value(StateNames.PACKED))
        assertEquals("app-value", log.attributes[StateNames.SEQ])
        assertFalse(log.attributes.containsKey("${StateNames.VALUE_PREFIX}screen"))
    }

    @Test
    fun `an app exit record gets no state`() {
        state.set("screen", "Home")
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbType.System.Exit.key, EmbType.System.Exit.value)
        }

        emit(log, appHasLogReceiver = true)

        assertTrue(sink.logsForNextBatch().single().attributes.orEmpty().none { it.key?.startsWith(StateNames.STEM) == true })
        assertTrue(log.attributes.keys.none { it.startsWith(StateNames.STEM) })
    }

    @Test
    fun `a native crash record has its dead process values packed and the plain ones removed from the stored copy`() {
        state.set("screen", "LiveScreen")
        val log = nativeCrash()

        emit(log, appHasLogReceiver = true)

        val stored = sink.logsForNextBatch().single()
        assertEquals("screen=Home;theme~dark", stored.value(StateNames.PACKED))
        assertTrue(stored.attributes.orEmpty().none { it.key?.startsWith(StateNames.VALUE_PREFIX) == true })
        assertTrue(stored.attributes.orEmpty().none { it.key?.startsWith(StateNames.VALUE_TYPE_PREFIX) == true })
        assertEquals("7", stored.value(StateNames.SEQ))
    }

    @Test
    fun `a native crash record keeps the plain values, with the number as a long and each stale marker as a boolean`() {
        state.set("screen", "LiveScreen")
        val log = nativeCrash()

        emit(log, appHasLogReceiver = true)

        val handed = externalExporter.exportedLogs.single().attributes
        assertEquals(7L, handed[StateNames.SEQ])
        assertEquals(true, handed["${StateNames.STALE_PREFIX}screen"])
        assertEquals("Home", handed["${StateNames.VALUE_PREFIX}screen"])
        assertFalse(handed.containsKey(StateNames.PACKED))
    }

    @Test
    fun `a native crash record with no dead process values gets no state`() {
        state.set("screen", "LiveScreen")
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(EmbType.System.NativeCrash.key, EmbType.System.NativeCrash.value)
        }

        emit(log, appHasLogReceiver = true)

        assertTrue(sink.logsForNextBatch().single().attributes.orEmpty().none { it.key?.startsWith(StateNames.STEM) == true })
    }

    @Test
    fun `the stored copy carries the observed time when it differs from the timestamp`() {
        val log = FakeReadWriteLogRecord(timestamp = 1_000L, observedTimestamp = 2_000L)

        emit(log)

        assertEquals("2000", sink.logsForNextBatch().single().value(StateNames.OBSERVED_TIME))
    }

    @Test
    fun `the stored copy carries no observed time when it equals the timestamp`() {
        state.set("screen", "Home")
        val log = FakeReadWriteLogRecord(timestamp = 1_000L, observedTimestamp = 1_000L)

        emit(log)

        assertNull(sink.logsForNextBatch().single().value(StateNames.OBSERVED_TIME))
    }

    @Test
    fun `an app-only record is never stored and goes only to external exporters`() {
        state.set("screen", "Home")
        val log = FakeReadWriteLogRecord(body = "for the app")
        val appOnly = appOnlyRecordContext(fakeOpenTelemetry(OtelSdkMode.REGULAR).context.root())

        processor(appHasLogReceiver = true, logSink = sink).onEmit(log, appOnly)

        assertEquals(0, sink.storedLogCount())
        assertEquals("for the app", externalExporter.exportedLogs.single().body)
    }

    @Test
    fun `through the real pipeline the stored copy is packed and the external exporter gets the plain form`() {
        state.set("screen", "Home")
        val pipeline = StatePipeline(state, StateRendering.ASSOCIATION, appHasLogReceiver = true)

        pipeline.sdk.sdkLogger.emit(body = "hello")

        assertEquals("screen=Home", pipeline.logSink.logsForNextBatch().single().value(StateNames.PACKED))
        val handed = pipeline.logExporter.exportedLogs.single().attributes
        assertEquals("Home", handed["${StateNames.VALUE_PREFIX}screen"])
        assertEquals(1L, handed[StateNames.SEQ])
        assertFalse(handed.containsKey(StateNames.PACKED))
    }

    private fun nativeCrash() = FakeReadWriteLogRecord().apply {
        setStringAttribute(EmbType.System.NativeCrash.key, EmbType.System.NativeCrash.value)
        setStringAttribute("${StateNames.VALUE_PREFIX}screen", "Home")
        setStringAttribute("${StateNames.VALUE_PREFIX}theme", "dark")
        setStringAttribute("${StateNames.VALUE_TYPE_PREFIX}theme", StateNames.SYSTEM)
        setStringAttribute(StateNames.SEQ, "7")
        setStringAttribute("${StateNames.STALE_PREFIX}screen", "true")
    }

    private fun processor(appHasLogReceiver: Boolean, logSink: LogSink) = EmbraceLogRecordProcessor(
        uuidSource = TestUuidSource(),
        metadataProvider = { emptyMap() },
        logRecordExporter = DefaultLogRecordExporter(
            logSink = logSink,
            externalExporters = listOf(externalExporter),
            exportCheck = { true },
            externalExportDispatcher = immediateExportDispatcher(),
        ),
        stateExport = StateExportConfig(state.recorder, StateRendering.ASSOCIATION, appHasLogReceiver),
    )

    private fun emit(log: FakeReadWriteLogRecord, appHasLogReceiver: Boolean = true, logSink: LogSink = sink) =
        processor(appHasLogReceiver, logSink).onEmit(log, context)

    private fun Log.value(key: String): String? = attributes.orEmpty().singleOrNull { it.key == key }?.data
}
