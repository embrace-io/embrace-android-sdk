package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.opentelemetry.kotlin.export.OperationResultCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

internal class PrivateTelemetryFilteringLogRecordExporterTest {

    private lateinit var delegate: FakeLogRecordExporter
    private lateinit var exporter: PrivateTelemetryFilteringLogRecordExporter

    @Before
    fun setUp() {
        delegate = FakeLogRecordExporter()
        exporter = PrivateTelemetryFilteringLogRecordExporter(delegate)
    }

    @Test
    fun `only non-private logs are forwarded`() {
        val public = log("public", "key" to "value")
        runBlocking { exporter.export(listOf(public, privateLog())) }
        assertSame(public, delegate.exportedLogs.single())
    }

    @Test
    fun `delegate is not called when every log is private`() {
        val result = runBlocking { exporter.export(listOf(privateLog())) }
        assertEquals(OperationResultCode.Success, result)
        assertEquals(0, delegate.exportCount)
    }

    @Test
    fun `private attributes are removed from forwarded logs only`() {
        val log = log("exception", EmbSessionAttributes.EMB_PRIVATE_SEND_MODE to "immediate", "key" to "value")
        runBlocking { exporter.export(listOf(log)) }
        val exported = delegate.exportedLogs.single()
        assertEquals("exception", exported.body)
        assertEquals(mapOf("key" to "value"), exported.attributes)
        assertEquals(2, log.attributes.size)
    }

    private fun privateLog() = log("private", PrivateSpan.key to PrivateSpan.value)

    private fun log(body: String, vararg attributes: Pair<String, String>) =
        FakeReadWriteLogRecord(body = body).apply {
            attributes.forEach { (key, value) -> setStringAttribute(key, value) }
        }
}
