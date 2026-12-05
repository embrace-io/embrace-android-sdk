package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.currentContext
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.logging.model.ReadWriteLogRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class PrivateTelemetryFilteringLogRecordProcessorTest {

    @Test
    fun `only non-private logs are forwarded`() {
        val delegate = FakeLogRecordProcessor()
        val processor = PrivateTelemetryFilteringLogRecordProcessor(delegate) { true }
        listOf(
            FakeReadWriteLogRecord(body = "public"),
            FakeReadWriteLogRecord(body = "private").apply { setStringAttribute(PrivateSpan.key, PrivateSpan.value) },
        ).forEach { processor.onEmit(it, currentContext()) }
        assertEquals(listOf("public"), delegate.processedLogBodies)
    }

    @Test
    fun `nothing is forwarded when the export check fails`() {
        val delegate = FakeLogRecordProcessor()
        val processor = PrivateTelemetryFilteringLogRecordProcessor(delegate) { false }
        processor.onEmit(FakeReadWriteLogRecord(body = "public"), currentContext())
        assertTrue(delegate.processedLogBodies.isEmpty())
    }

    @Test
    fun `reserved app state mutations are refused only when stateV2Enabled is true`() {
        val mutatingDelegate = object : LogRecordProcessor {
            override fun onEmit(log: ReadWriteLogRecord, context: Context) {
                log.setStringAttribute("emb.app.state.custom", "written")
                log.removeAttribute("emb.app.state.existing")
                log.setStringAttribute("app.other", "kept")
            }

            override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
            override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
        }

        val recordV1 = FakeReadWriteLogRecord(body = "v1").apply {
            setStringAttribute("emb.app.state.existing", "initial")
        }
        PrivateTelemetryFilteringLogRecordProcessor(mutatingDelegate, stateV2Enabled = false) { true }
            .onEmit(recordV1, currentContext())
        assertEquals("written", recordV1.attributes["emb.app.state.custom"])
        assertNull(recordV1.attributes["emb.app.state.existing"])
        assertEquals("kept", recordV1.attributes["app.other"])

        val recordV2 = FakeReadWriteLogRecord(body = "v2").apply {
            setStringAttribute("emb.app.state.existing", "initial")
        }
        PrivateTelemetryFilteringLogRecordProcessor(mutatingDelegate, stateV2Enabled = true) { true }
            .onEmit(recordV2, currentContext())
        assertNull(recordV2.attributes["emb.app.state.custom"])
        assertEquals("initial", recordV2.attributes["emb.app.state.existing"])
        assertEquals("kept", recordV2.attributes["app.other"])
    }
}
