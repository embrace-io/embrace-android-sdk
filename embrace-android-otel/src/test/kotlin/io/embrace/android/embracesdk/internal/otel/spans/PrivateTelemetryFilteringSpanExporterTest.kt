package io.embrace.android.embracesdk.internal.otel.spans

import io.embrace.android.embracesdk.fakes.FakeReadWriteSpan
import io.embrace.android.embracesdk.fakes.FakeSpan
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.semconv.EmbTelemetryAttributes
import io.opentelemetry.kotlin.export.OperationResultCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

internal class PrivateTelemetryFilteringSpanExporterTest {

    private lateinit var delegate: FakeSpanExporter
    private lateinit var exporter: PrivateTelemetryFilteringSpanExporter

    @Before
    fun setUp() {
        delegate = FakeSpanExporter()
        exporter = PrivateTelemetryFilteringSpanExporter(delegate)
    }

    @Test
    fun `only non-private spans are forwarded`() {
        val public = span("public", "key" to "value")
        runBlocking { exporter.export(listOf(public, privateSpan())) }
        assertSame(public, delegate.exportedSpans.single())
    }

    @Test
    fun `delegate is not called when every span is private`() {
        val result = runBlocking { exporter.export(listOf(privateSpan())) }
        assertEquals(OperationResultCode.Success, result)
        assertEquals(0, delegate.exportCount)
    }

    @Test
    fun `private attributes are removed from forwarded spans only`() {
        val session = span(
            "emb-session",
            "emb.private.applied_limit.span.drop" to "1",
            "emb.private.slow_callback.provider.count" to "1",
            "emb.usage.start_span" to "1",
            EmbTelemetryAttributes.EMB_STORAGE_USED to "12",
            EmbTelemetryAttributes.EMB_IS_EMULATOR to "false",
            "emb.privateer" to "kept",
            "key" to "value",
        )
        runBlocking { exporter.export(listOf(session)) }
        val exported = delegate.exportedSpans.single()
        assertEquals("emb-session", exported.name)
        assertEquals(session.spanContext, exported.spanContext)
        assertEquals(mapOf("emb.privateer" to "kept", "key" to "value"), exported.attributes)
        assertEquals(7, session.attributes.size)
    }

    private fun privateSpan() = span("private", PrivateSpan.key to PrivateSpan.value)

    private fun span(name: String, vararg attributes: Pair<String, String>) =
        FakeReadWriteSpan(FakeSpan(name = name).apply { attrs.putAll(attributes) })
}
