package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.opentelemetry.kotlin.context.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class PrivateTelemetryFilteringLogRecordProcessorTest {

    @Test
    fun `only non-private logs are forwarded`() {
        val delegate = FakeLogRecordProcessor()
        val processor = PrivateTelemetryFilteringLogRecordProcessor(
            delegate = delegate,
            limitedRecords = LimitedLogRecordHandoff(),
            releasesView = true,
            exportCheck = { true },
        )
        listOf(
            FakeReadWriteLogRecord(body = "public"),
            FakeReadWriteLogRecord(body = "private").apply { setStringAttribute(PrivateSpan.key, PrivateSpan.value) },
        ).forEach { processor.onEmit(it, Context.current()) }
        assertEquals(listOf("public"), delegate.processedLogBodies)
    }

    @Test
    fun `nothing is forwarded when the export check fails`() {
        val delegate = FakeLogRecordProcessor()
        val processor = PrivateTelemetryFilteringLogRecordProcessor(
            delegate = delegate,
            limitedRecords = LimitedLogRecordHandoff(),
            releasesView = true,
            exportCheck = { false },
        )
        processor.onEmit(FakeReadWriteLogRecord(body = "public"), Context.current())
        assertTrue(delegate.processedLogBodies.isEmpty())
    }
}
