package io.embrace.android.embracesdk.internal.injection

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.internal.config.resolved.AppStateConfig
import io.embrace.android.embracesdk.internal.config.resolved.AutoDataCaptureConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import io.embrace.android.embracesdk.internal.otel.config.ExternalOtelConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class StateCaptureTest {

    private lateinit var workerThreadPool: WorkerThreadPoolImpl

    @Before
    fun setUp() {
        workerThreadPool = WorkerThreadPoolImpl(FakeErrorHandler())
    }

    @After
    fun tearDown() {
        workerThreadPool.close()
    }

    @Test
    fun `nothing is created unless the switch, state capture and multi-file persistence are all on`() {
        assertNull(create(EmbraceConfig()))
        assertNull(create(config(journaling = false)))
        assertNull(create(config(stateCapture = false)))
        assertNull(create(config(multiFile = false)))
        assertNotNull(create(config()))
    }

    @Test
    fun `an app with no processor or exporter of its own gets no event emitter and is marked as receiving nothing`() {
        val capture = checkNotNull(create(config(), ExternalOtelConfig()))
        assertNull(capture.eventEmitter)
        assertFalse(capture.association.appReceivesLogs)
        assertFalse(capture.association.appReceivesSpans)
    }

    @Test
    fun `an app that receives logs is set up by default with numbers only on spans and with an event emitter`() {
        listOf(
            ExternalOtelConfig().apply { addLogExporter(FakeLogRecordExporter()) },
            ExternalOtelConfig().apply { addLogRecordProcessor(FakeLogRecordProcessor()) },
            ExternalOtelConfig().apply {
                addLogExporter(FakeLogRecordExporter())
                addSpanExporter(FakeSpanExporter())
            },
        ).forEach { external ->
            val capture = checkNotNull(create(config(), external))
            assertFalse(capture.association.verbose)
            assertTrue(capture.association.appReceivesLogs)
            assertNotNull(capture.eventEmitter)
        }
    }

    @Test
    fun `an app that only receives spans is set up by default with values on spans and with no event emitter`() {
        listOf(
            ExternalOtelConfig().apply { addSpanExporter(FakeSpanExporter()) },
            ExternalOtelConfig().apply { addSpanProcessor(FakeSpanProcessor()) },
        ).forEach { external ->
            val capture = checkNotNull(create(config(), external))
            assertTrue(capture.association.verbose)
            assertTrue(capture.association.appReceivesSpans)
            assertFalse(capture.association.appReceivesLogs)
            assertNull(capture.eventEmitter)
        }
    }

    @Test
    fun `the config file's choice of what spans carry wins over the default for what the app receives`() {
        val receivesLogs = ExternalOtelConfig().apply {
            addLogExporter(FakeLogRecordExporter())
            addSpanExporter(FakeSpanExporter())
        }
        val receivesSpansOnly = ExternalOtelConfig().apply { addSpanExporter(FakeSpanExporter()) }

        assertTrue(checkNotNull(create(config(rendering = "verbose"), receivesLogs)).association.verbose)
        assertFalse(checkNotNull(create(config(rendering = "association"), receivesSpansOnly)).association.verbose)

        // anything else is no choice, and the default for what the app receives holds
        assertFalse(checkNotNull(create(config(rendering = "everything"), receivesLogs)).association.verbose)
        assertTrue(checkNotNull(create(config(rendering = "VERBOSE"), receivesSpansOnly)).association.verbose)
        assertEquals(false, checkNotNull(create(config(rendering = ""), receivesLogs)).association.verbose)
    }

    private fun config(
        journaling: Boolean = true,
        stateCapture: Boolean = true,
        multiFile: Boolean = true,
        rendering: String = "",
    ) = EmbraceConfig(
        appState = { AppStateConfig(enabled = { journaling }, rendering = { rendering }) },
        autoDataCapture = { AutoDataCaptureConfig(stateCaptureEnabled = { stateCapture }) },
        persistence = { PersistenceConfig(multiFileEnabled = { multiFile }) },
    )

    private fun create(config: EmbraceConfig, external: ExternalOtelConfig = ExternalOtelConfig()): StateCapture? =
        createStateCapture(
            configService = FakeConfigService(config = config),
            clock = FakeClock(),
            telemetryService = FakeInternalTelemetryService(),
            errorHandler = FakeErrorHandler(),
            externalOtelConfig = external,
            workerThreadPool = workerThreadPool,
            loggerSupplier = { error("no log is emitted while it is created") },
            openTelemetrySupplier = { error("nothing is read from OpenTelemetry while it is created") },
            processIdentifierProvider = { "process" },
        )
}
