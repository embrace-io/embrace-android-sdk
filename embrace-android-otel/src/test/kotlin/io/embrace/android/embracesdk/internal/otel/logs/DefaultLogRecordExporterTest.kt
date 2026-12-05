package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.internal.otel.export.ExternalExportDispatcher
import io.embrace.android.embracesdk.internal.otel.export.immediateExportDispatcher
import io.embrace.android.embracesdk.internal.otel.payload.toEmbracePayload
import io.embrace.android.embracesdk.internal.otel.sdk.StoreDataResult
import io.embrace.android.embracesdk.internal.payload.Log
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.data.LogRecordData
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

internal class DefaultLogRecordExporterTest {

    private fun exporter(
        logSink: LogSink,
        externalExporters: List<LogRecordExporter> = emptyList(),
        dispatcher: ExternalExportDispatcher = immediateExportDispatcher(),
    ) = DefaultLogRecordExporter(
        logSink = logSink,
        externalExporters = externalExporters,
        exportCheck = { true },
        externalExportDispatcher = dispatcher,
    )

    @Test
    fun `export() should store logs in LogSink`() {
        val logSink: LogSink = LogSinkImpl(FakeErrorHandler())
        val data = FakeReadWriteLogRecord()

        runBlocking { exporter(logSink).export(listOf(FakeReadWriteLogRecord())) }

        assertFalse(logSink.logsForNextBatch().isEmpty())
        assertEquals(data.toEmbracePayload(), logSink.logsForNextBatch()[0])
    }

    @Test
    fun `logs reach the sink before exportInline() returns`() {
        val logSink: LogSink = LogSinkImpl(FakeErrorHandler())
        val exporter =
            exporter(logSink, listOf(FakeLogRecordExporter()), ExternalExportDispatcher(FakeErrorHandler()))

        exporter.exportInline(listOf(FakeReadWriteLogRecord()))

        assertEquals(1, logSink.logsForNextBatch().size)
    }

    @Test
    fun `external export runs off the calling thread and is awaited by forceFlush()`() {
        val exportThreads = mutableListOf<String>()
        val threadRecordingExporter = object : LogRecordExporter {
            override suspend fun export(telemetry: List<LogRecordData>): OperationResultCode {
                exportThreads += Thread.currentThread().name
                return OperationResultCode.Success
            }

            override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
            override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
        }
        val exporter =
            exporter(LogSinkImpl(FakeErrorHandler()), listOf(threadRecordingExporter), ExternalExportDispatcher(FakeErrorHandler()))

        exporter.exportInline(listOf(FakeReadWriteLogRecord()))
        runBlocking { exporter.forceFlush() }

        assertTrue(exportThreads.single().startsWith("emb-otel-export"))
    }

    @Test
    fun `external exporters receive the record as it was when exported`() {
        val pendingExports = ArrayDeque<Runnable>()
        val dispatcher =
            ExternalExportDispatcher(FakeErrorHandler()) { Executor(pendingExports::add).asCoroutineDispatcher() }
        val externalExporter = FakeLogRecordExporter()
        val log = FakeReadWriteLogRecord(body = "original")

        exporter(LogSinkImpl(FakeErrorHandler()), listOf(externalExporter), dispatcher).exportInline(listOf(log))
        log.body = "mutated"
        log.setStringAttribute("late", "value")
        while (pendingExports.isNotEmpty()) {
            pendingExports.removeFirst().run()
        }

        val exported = externalExporter.exportedLogs.single()
        assertEquals("original", exported.body)
        assertFalse(exported.attributes.containsKey("late"))
    }

    @Test
    fun `a throwing external exporter neither stops the others nor fails the internal store`() {
        val logSink: LogSink = LogSinkImpl(FakeErrorHandler())
        val throwingExporter = object : LogRecordExporter {
            override suspend fun export(telemetry: List<LogRecordData>): OperationResultCode =
                throw RuntimeException("boom")

            override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
            override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
        }
        val workingExporter = FakeLogRecordExporter()

        val result = exporter(logSink, listOf(throwingExporter, workingExporter))
            .exportInline(listOf(FakeReadWriteLogRecord()))

        assertEquals(OperationResultCode.Success, result)
        assertEquals(1, logSink.logsForNextBatch().size)
        assertEquals(1, workingExporter.exportedLogs.size)
    }

    @Test
    fun `nothing is exported when the export check fails`() {
        val logSink: LogSink = LogSinkImpl(FakeErrorHandler())
        val externalExporter = FakeLogRecordExporter()
        val exporter = DefaultLogRecordExporter(
            logSink = logSink,
            externalExporters = listOf(externalExporter),
            exportCheck = { false },
            externalExportDispatcher = immediateExportDispatcher(),
        )

        assertEquals(OperationResultCode.Success, exporter.exportInline(listOf(FakeReadWriteLogRecord())))

        assertTrue(logSink.logsForNextBatch().isEmpty())
        assertTrue(externalExporter.exportedLogs.isEmpty())
    }

    @Test
    fun `the stored copy is stored before the record is changed for the app's exporters`() {
        val logSink: LogSink = LogSinkImpl(FakeErrorHandler())
        val external = FakeLogRecordExporter()
        val record = FakeReadWriteLogRecord(body = "log")
        val embraceCopy = record.toEmbracePayload()
        var storedWhenChanged = -1

        val result = exporter(logSink, listOf(external)).exportInline(record, embraceCopy) {
            storedWhenChanged = logSink.storedLogCount()
            record.setStringAttribute("added-after-store", "value")
        }

        assertEquals(OperationResultCode.Success, result)
        assertEquals(1, storedWhenChanged)
        assertEquals(listOf(embraceCopy), logSink.logsForNextBatch())
        assertEquals("value", external.exportedLogs.single().attributes["added-after-store"])
    }

    @Test
    fun `a record whose copy is not stored is still changed and is withheld from the app's exporters`() {
        val failingSink = object : LogSink by LogSinkImpl(FakeErrorHandler()) {
            override fun storeLogs(logs: List<Log>): StoreDataResult = StoreDataResult.FAILURE
        }
        val external = FakeLogRecordExporter()
        val record = FakeReadWriteLogRecord(body = "log")

        val result = exporter(failingSink, listOf(external)).exportInline(record, record.toEmbracePayload()) {
            record.setStringAttribute("added-after-store", "value")
        }

        assertEquals(OperationResultCode.Failure, result)
        assertEquals("value", record.attributes["added-after-store"])
        assertTrue(external.exportedLogs.isEmpty())
    }

    @Test
    fun `a record for the app's exporters alone is never stored`() {
        val logSink: LogSink = LogSinkImpl(FakeErrorHandler())
        val external = FakeLogRecordExporter()

        exporter(logSink, listOf(external)).exportToApp(FakeReadWriteLogRecord(body = "for the app"))

        assertEquals(0, logSink.storedLogCount())
        assertEquals("for the app", external.exportedLogs.single().body)
    }
}
