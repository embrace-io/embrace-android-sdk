package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.otel.export.ExternalExportDispatcher
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.otel.state.OtelContextKeys
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.state.DeadProcessStateStamp
import io.embrace.android.embracesdk.internal.state.SdkLogKind
import io.embrace.android.embracesdk.internal.state.SdkLogMeta
import io.embrace.android.embracesdk.internal.state.StateEntry
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateSnapshotReader
import io.embrace.android.embracesdk.internal.state.StateV2Constants
import io.opentelemetry.kotlin.context.rootContext
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class EmbraceLogRecordProcessorStateTest {

    @Test
    fun `store failure still writes plain stamp to record for processors and skips external exporters`() {
        val failingSink = object : LogSink {
            override fun storeLogs(logs: List<Log>): StoreDataResult = StoreDataResult.FAILURE
            override fun logsForNextBatch(): List<Log> = emptyList()
            override fun storedLogCount(): Int = 0
            override fun flushBatch(): List<Log> = emptyList()
            override fun pollUnbatchedLog(): LogRequest<Log>? = null
            override fun registerLogStoredCallback(onLogsStored: () -> Unit) {}
        }
        val externalExporter = FakeLogRecordExporter()
        val dispatcher = ExternalExportDispatcher(FakeErrorHandler())
        val defaultExporter = DefaultLogRecordExporter(
            logSink = failingSink,
            externalExporters = listOf(externalExporter),
            exportCheck = { true },
            externalExportDispatcher = dispatcher,
        )
        val snap = StateSnapshot(
            seq = 5L,
            recordedAtMs = 100L,
            entries = arrayOf(StateEntry("network", "wifi", false)),
        )
        val reader = object : StateSnapshotReader {
            override fun currentSnapshot(): StateSnapshot = snap
            override fun snapshotAt(timeMs: Long): StateSnapshot = snap
            override fun reportHostedState(name: String?, value: String?, timestampMs: Long) {}
        }
        val processor = EmbraceLogRecordProcessor(
            uuidSource = TestUuidSource(),
            metadataProvider = { emptyMap() },
            logRecordExporter = defaultExporter,
            clock = FakeClock(100L),
            stateSnapshotReader = reader,
            hasCustomerLogReceivers = true,
        )
        val record = FakeReadWriteLogRecord()
        processor.onEmit(record, rootContext())
        dispatcher.shutdown()

        assertEquals(5L, record.attributes[StateV2Constants.ATTR_SEQ])
        assertEquals("wifi", record.attributes["${StateV2Constants.PREFIX_VALUE}network"])
        assertFalse(record.attributes.containsKey(StateV2Constants.ATTR_PACKED))
        assertTrue(externalExporter.exportedLogs.isEmpty())
    }

    @Test
    fun `plain stamp writes seq then stale marks then value type immediately before value`() {
        val storedLogs = mutableListOf<Log>()
        val okSink = object : LogSink {
            override fun storeLogs(logs: List<Log>): StoreDataResult {
                storedLogs.addAll(logs)
                return StoreDataResult.SUCCESS
            }

            override fun logsForNextBatch(): List<Log> = emptyList()
            override fun storedLogCount(): Int = storedLogs.size
            override fun flushBatch(): List<Log> = emptyList()
            override fun pollUnbatchedLog(): LogRequest<Log>? = null
            override fun registerLogStoredCallback(onLogsStored: () -> Unit) {}
        }
        val dispatcher = ExternalExportDispatcher(FakeErrorHandler())
        val defaultExporter = DefaultLogRecordExporter(
            logSink = okSink,
            externalExporters = emptyList(),
            exportCheck = { true },
            externalExportDispatcher = dispatcher,
        )
        val reader = object : StateSnapshotReader {
            override fun currentSnapshot(): StateSnapshot = StateSnapshot.EMPTY
            override fun snapshotAt(timeMs: Long): StateSnapshot = StateSnapshot.EMPTY
            override fun reportHostedState(name: String?, value: String?, timestampMs: Long) {}
        }
        val processor = EmbraceLogRecordProcessor(
            uuidSource = TestUuidSource(),
            metadataProvider = { emptyMap() },
            logRecordExporter = defaultExporter,
            clock = FakeClock(100L),
            stateSnapshotReader = reader,
            hasCustomerLogReceivers = true,
        )
        val deadStamp = DeadProcessStateStamp(
            seq = 12L,
            entries = listOf(
                StateEntry("screen-automatic", "Initializing", isSystem = true),
                StateEntry("network", "wifi", isSystem = false),
            ),
            staleStates = setOf("network"),
        )
        val ctx = rootContext().set(
            OtelContextKeys.SDK_LOG_META,
            SdkLogMeta(
                kind = SdkLogKind.NATIVE_CRASH,
                callerSuppliedTimestamp = true,
                observedTimeNanos = 100_000_000L,
                deadProcessState = deadStamp,
            ),
        )
        val base = FakeReadWriteLogRecord()
        val writtenOrder = mutableListOf<String>()
        val record = object : ReadWriteLogRecord by base {
            override fun setBooleanAttribute(key: String, value: Boolean) {
                writtenOrder.add(key)
                base.setBooleanAttribute(key, value)
            }

            override fun setStringAttribute(key: String, value: String) {
                writtenOrder.add(key)
                base.setStringAttribute(key, value)
            }

            override fun setLongAttribute(key: String, value: Long) {
                writtenOrder.add(key)
                base.setLongAttribute(key, value)
            }
        }
        record.setStringAttribute("own.attr", "v")
        processor.onEmit(record, ctx)
        dispatcher.shutdown()

        val stateKeys = writtenOrder.filter { it.startsWith(StateV2Constants.STATE_ATTR_STEM) }
        assertEquals(
            listOf(
                StateV2Constants.ATTR_SEQ,
                "${StateV2Constants.PREFIX_STALE}network",
                "${StateV2Constants.PREFIX_VALUE_TYPE}screen-automatic",
                "${StateV2Constants.PREFIX_VALUE}screen-automatic",
                "${StateV2Constants.PREFIX_VALUE}network",
            ),
            stateKeys,
        )
    }
}
