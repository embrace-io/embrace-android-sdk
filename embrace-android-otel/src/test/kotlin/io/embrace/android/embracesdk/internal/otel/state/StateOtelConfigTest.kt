package io.embrace.android.embracesdk.internal.otel.state

import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.fakes.FakeStateSnapshotSource
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import io.embrace.android.embracesdk.internal.state.StateRendering
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class StateOtelConfigTest {

    @Test
    fun `nothing is rendered without app receivers`() {
        val config = create(null, ExternalOtelConfig())
        assertNull(config.rendering)
        assertFalse(config.hasAppLogReceivers)
        assertNull(create("verbose", ExternalOtelConfig()).rendering)
    }

    @Test
    fun `log exporter defaults to association`() {
        val config = create(null, ExternalOtelConfig().apply { addLogExporter(FakeLogRecordExporter()) })
        assertEquals(StateRendering.ASSOCIATION, config.rendering)
        assertTrue(config.hasAppLogReceivers)
    }

    @Test
    fun `log processor defaults to association even beside a span exporter`() {
        val external = ExternalOtelConfig().apply {
            addLogRecordProcessor(FakeLogRecordProcessor())
            addSpanExporter(FakeSpanExporter())
        }
        assertEquals(StateRendering.ASSOCIATION, create(null, external).rendering)
    }

    @Test
    fun `span receivers alone default to verbose`() {
        val exporterOnly = create(null, ExternalOtelConfig().apply { addSpanExporter(FakeSpanExporter()) })
        assertEquals(StateRendering.VERBOSE, exporterOnly.rendering)
        val processorOnly = create(null, ExternalOtelConfig().apply { addSpanProcessor(FakeSpanProcessor()) })
        assertEquals(StateRendering.VERBOSE, processorOnly.rendering)
        assertTrue(processorOnly.verbose)
        assertFalse(processorOnly.hasAppLogReceivers)
    }

    @Test
    fun `app setting overrides the default`() {
        val logs = ExternalOtelConfig().apply { addLogExporter(FakeLogRecordExporter()) }
        assertEquals(StateRendering.VERBOSE, create("verbose", logs).rendering)
        val spans = ExternalOtelConfig().apply { addSpanExporter(FakeSpanExporter()) }
        assertEquals(StateRendering.ASSOCIATION, create("association", spans).rendering)
    }

    @Test
    fun `unknown setting gives the default`() {
        val logs = ExternalOtelConfig().apply { addLogExporter(FakeLogRecordExporter()) }
        assertEquals(StateRendering.ASSOCIATION, create("Verbose", logs).rendering)
        val spans = ExternalOtelConfig().apply { addSpanExporter(FakeSpanExporter()) }
        assertEquals(StateRendering.VERBOSE, create("assoc", spans).rendering)
    }

    @Test
    fun `receivers added after creation change nothing`() {
        val external = ExternalOtelConfig()
        val config = create(null, external)
        external.addLogExporter(FakeLogRecordExporter())
        assertNull(config.rendering)
        assertFalse(config.hasAppLogReceivers)
    }

    private fun create(setting: String?, external: ExternalOtelConfig) =
        StateOtelConfig(FakeStateSnapshotSource(), setting, external)
}
