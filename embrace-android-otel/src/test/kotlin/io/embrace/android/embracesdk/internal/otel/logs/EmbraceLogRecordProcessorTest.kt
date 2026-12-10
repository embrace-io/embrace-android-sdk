@file:OptIn(ExperimentalSemconv::class)

package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.fakes.FakeStateSnapshots
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.otel.state.AppReceiversOnly
import io.embrace.android.embracesdk.internal.otel.state.LogStamper
import io.embrace.android.embracesdk.internal.state.StateAttributes
import io.embrace.android.embracesdk.internal.state.model.StateValue
import io.embrace.android.embracesdk.semconv.EmbCommonAttributes
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.embrace.android.embracesdk.semconv.ExperimentalSemconv
import io.opentelemetry.kotlin.context.currentContext
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.semconv.LogAttributes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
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
            stamper = LogStamper(clock = FakeClock(), stateSnapshots = null, stampRecords = false),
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
    fun `a log with nothing to stamp is exported as it always was`() {
        val log = FakeReadWriteLogRecord()
        processor.onEmit(log)

        assertEquals(listOf<LogRecordData>(log), logRecordExporter.exportedLogs)
        assertTrue(logRecordExporter.embraceCopies.isEmpty())
    }

    @Test
    fun `the stored copy gets the packed form and the record gets the plain form only afterwards`() {
        val log = FakeReadWriteLogRecord().apply { setStringAttribute("custom", "attr") }
        journaledProcessor(stampRecords = true).onEmit(log)

        val embraceCopy = logRecordExporter.embraceCopies.single().attributes.orEmpty().associate { it.key to it.data }
        assertEquals("network=wifi", embraceCopy[StateAttributes.PACKED])
        assertEquals("3", embraceCopy[StateAttributes.SEQUENCE])
        assertEquals("attr", embraceCopy["custom"])
        assertEquals("foo", embraceCopy[SESSION_ATTRIBUTE_NAME])
        assertFalse(embraceCopy.containsKey(StateAttributes.VALUE_PREFIX + "network"))

        assertSame(log, logRecordExporter.exportedLogs.single())
        assertEquals("wifi", log.attributes[StateAttributes.VALUE_PREFIX + "network"])
        assertEquals(3L, log.attributes[StateAttributes.SEQUENCE])
        assertFalse(log.attributes.containsKey(StateAttributes.PACKED))
    }

    @Test
    fun `the record gets no plain form where nothing of the app's receives logs`() {
        val log = FakeReadWriteLogRecord()
        journaledProcessor(stampRecords = false).onEmit(log)

        assertEquals(1, logRecordExporter.embraceCopies.size)
        assertFalse(log.attributes.containsKey(StateAttributes.SEQUENCE))
    }

    @Test
    fun `what an app sets under the stem reaches neither the stored copy nor the record`() {
        val forgedKey = StateAttributes.STEM + "forged"
        val log = FakeReadWriteLogRecord().apply {
            setStringAttribute(forgedKey, "app")
            setStringAttribute(StateAttributes.PACKED, "app")
        }
        journaledProcessor(stampRecords = true).onEmit(log)

        val embraceCopy = logRecordExporter.embraceCopies.single().attributes.orEmpty().associate { it.key to it.data }
        assertFalse(embraceCopy.containsKey(forgedKey))
        assertEquals("network=wifi", embraceCopy[StateAttributes.PACKED])
        assertFalse(log.attributes.containsKey(forgedKey))
        assertFalse(log.attributes.containsKey(StateAttributes.PACKED))
    }

    @Test
    fun `a record made for the app's receivers alone gets a record id and nothing of the session or of state`() {
        val log = FakeReadWriteLogRecord(eventName = "for-the-app")
        journaledProcessor(stampRecords = true).onEmit(log, AppReceiversOnly.CONTEXT)

        assertSame(log, logRecordExporter.appOnlyLogs.single())
        assertTrue(logRecordExporter.exportedLogs.isEmpty())
        assertTrue(logRecordExporter.embraceCopies.isEmpty())
        assertEquals(setOf(LogAttributes.LOG_RECORD_UID), log.attributes.keys)
    }

    @Test
    fun `an app's record with the same event name as one made for the app's receivers is stored as any other`() {
        val log = FakeReadWriteLogRecord(eventName = StateAttributes.CHANGE_EVENT_NAME)
        journaledProcessor(stampRecords = true).onEmit(log)

        assertTrue(logRecordExporter.appOnlyLogs.isEmpty())
        assertEquals(1, logRecordExporter.embraceCopies.size)
    }

    @Test
    fun `an experiment records attribute value on logs that are not native crashes is erased if set`() {
        val noExperimentsProcessor = EmbraceLogRecordProcessor(
            uuidSource = TestUuidSource(),
            metadataProvider = { METADATA - EmbCommonAttributes.EMB_EXPERIMENTS },
            logRecordExporter = logRecordExporter,
            stamper = LogStamper(clock = FakeClock(), stateSnapshots = null, stampRecords = false),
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

    private fun journaledProcessor(stampRecords: Boolean) = EmbraceLogRecordProcessor(
        uuidSource = TestUuidSource(),
        metadataProvider = { METADATA },
        logRecordExporter = logRecordExporter,
        stamper = LogStamper(
            clock = FakeClock(),
            stateSnapshots = FakeStateSnapshots(
                FakeStateSnapshots.snapshotOf(3, "network" to StateValue.of("wifi", generated = false)),
            ),
            stampRecords = stampRecords,
        ),
    )

    private fun EmbraceLogRecordProcessor.onEmit(log: FakeReadWriteLogRecord) =
        onEmit(log, currentContext())

    private companion object {
        const val SESSION_ATTRIBUTE_NAME = "session-attr"
        const val EXPERIMENT_RECORDS = "e:checkout-flow:variant-a:1000;f:dark-mode::2000"
        const val DEAD_PROCESS_EXPERIMENT_RECORDS = "e:dead-exp:variant-z:500"
        val METADATA = mapOf(
            SESSION_ATTRIBUTE_NAME to "foo",
            EmbSessionAttributes.EMB_SESSION_PART_ID to "my-session-part",
            EmbCommonAttributes.EMB_EXPERIMENTS to EXPERIMENT_RECORDS,
        )
    }
}
