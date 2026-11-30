package io.embrace.android.embracesdk.internal.otel.config

import io.embrace.android.embracesdk.fakes.FakeAttributesMutator
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.embrace.android.embracesdk.fakes.FakeReadWriteSpan
import io.embrace.android.embracesdk.fakes.FakeSpan
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.fakes.TestUuidSource
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.otel.export.immediateExportDispatcher
import io.embrace.android.embracesdk.internal.otel.logs.LogSinkImpl
import io.embrace.android.embracesdk.internal.otel.spans.SpanRepository
import io.embrace.android.embracesdk.internal.otel.state.StateAssociation
import io.embrace.android.embracesdk.internal.otel.state.StateRendering
import io.embrace.android.embracesdk.internal.state.DeadProcessStateStamps
import io.embrace.android.embracesdk.internal.state.StateSnapshot
import io.embrace.android.embracesdk.internal.state.StateSnapshotSource
import io.opentelemetry.kotlin.NoopOpenTelemetry
import io.opentelemetry.kotlin.semconv.AndroidAttributes
import io.opentelemetry.kotlin.semconv.DeviceAttributes
import io.opentelemetry.kotlin.semconv.OsAttributes
import io.opentelemetry.kotlin.semconv.ServiceAttributes
import io.opentelemetry.kotlin.semconv.TelemetryAttributes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class OtelSdkConfigTest {

    @Test
    fun `check resource attributes`() {
        val systemInfo = SystemInfo(
            osName = "testOS",
            osType = "testOsType",
            osBuild = "testBuild",
            osVersion = "testOsVersionName",
            androidOsApiLevel = "99",
            deviceManufacturer = "testManufacturer",
            deviceModel = "testModel",
        )

        val configuration = OtelSdkConfig(
            spanRepository = SpanRepository(FakeErrorHandler()),
            logSink = LogSinkImpl(FakeErrorHandler()),
            sdkName = "sdk",
            sdkVersion = "1.0",
            appVersion = "2.5.1",
            packageName = "com.test.app",
            systemInfo = systemInfo,
            uuidSource = TestUuidSource(),
            externalExportDispatcher = immediateExportDispatcher(),
        )

        val attrs = FakeAttributesMutator().apply(configuration.resourceAction).attributes
        val expected = mapOf(
            ServiceAttributes.SERVICE_NAME to configuration.packageName,
            ServiceAttributes.SERVICE_VERSION to configuration.appVersion,
            TelemetryAttributes.TELEMETRY_DISTRO_NAME to configuration.sdkName,
            TelemetryAttributes.TELEMETRY_DISTRO_VERSION to configuration.sdkVersion,
            OsAttributes.OS_NAME to systemInfo.osName,
            OsAttributes.OS_VERSION to systemInfo.osVersion,
            OsAttributes.OS_TYPE to systemInfo.osType,
            OsAttributes.OS_BUILD_ID to systemInfo.osBuild,
            AndroidAttributes.ANDROID_OS_API_LEVEL to systemInfo.androidOsApiLevel,
            DeviceAttributes.DEVICE_MANUFACTURER to systemInfo.deviceManufacturer,
            DeviceAttributes.DEVICE_MODEL_IDENTIFIER to systemInfo.deviceModel,
            DeviceAttributes.DEVICE_MODEL_NAME to systemInfo.deviceModel,
        ).mapKeys { it.key }
        assertEquals(expected, attrs)
    }

    @Test
    fun `external processors are gated by disableDataExport`() {
        val spanProcessor = FakeSpanProcessor()
        val logProcessor = FakeLogRecordProcessor()
        val configuration = config(
            ExternalOtelConfig().apply {
                addSpanProcessor(spanProcessor)
                addLogRecordProcessor(logProcessor)
            },
        )
        val span = FakeReadWriteSpan(FakeSpan(name = "span"))
        val log = FakeReadWriteLogRecord(body = "log")
        val context = NoopOpenTelemetry.context.current()
        configuration.externalSpanProcessors.single().onEnd(span)
        configuration.externalLogRecordProcessors.single().onEmit(log, context)
        configuration.disableDataExport()
        configuration.externalSpanProcessors.single().onEnd(span)
        configuration.externalLogRecordProcessors.single().onEmit(log, context)
        assertEquals(listOf("span"), spanProcessor.endedSpanNames)
        assertEquals(listOf("log"), logProcessor.processedLogBodies)
    }

    @Test
    fun `close shuts down external exporters and processors`() {
        val spanExporter = FakeSpanExporter()
        val logExporter = FakeLogRecordExporter()
        val spanProcessor = FakeSpanProcessor()
        val logProcessor = FakeLogRecordProcessor()
        val configuration = config(
            ExternalOtelConfig().apply {
                addSpanExporter(spanExporter)
                addLogExporter(logExporter)
                addSpanProcessor(spanProcessor)
                addLogRecordProcessor(logProcessor)
            },
        )
        configuration.close()
        assertEquals(1, spanExporter.shutdownCount)
        assertEquals(1, logExporter.shutdownCount)
        assertEquals(1, spanProcessor.shutdownCount)
        assertEquals(1, logProcessor.shutdownCount)
    }

    @Test
    fun `the process identifier on the resource is the SDK's whatever the app set under that name`() {
        val external = ExternalOtelConfig().apply {
            setResourceAttribute("emb.process_identifier", "set by the app")
            setResourceAttribute("mine", "kept")
        }
        val withStates = config(external, StateAssociation(NoStates, DeadProcessStateStamps(), null))
        val attributes = FakeAttributesMutator().apply(withStates.resourceAction).attributes
        assertEquals(withStates.processIdentifier, attributes["emb.process_identifier"])
        assertEquals("kept", attributes["mine"])

        // with the newer state model off the SDK writes no such attribute, and the app's stays as it set it
        val without = FakeAttributesMutator().apply(config(external).resourceAction).attributes
        assertEquals("set by the app", without["emb.process_identifier"])
    }

    @Test
    fun `how app state is shown to an app depends on what the app registered`() {
        val association = StateAssociation(NoStates, DeadProcessStateStamps(), null)

        // with nothing registered there is nobody to show anything to, so nothing is prepared
        with(config(ExternalOtelConfig(), association)) {
            assertNull(stateRendering)
            assertFalse(stateEventsWanted)
            assertEquals(0, externalSpanProcessors.size)
        }
        with(config(ExternalOtelConfig().apply { addSpanExporter(FakeSpanExporter()) }, association)) {
            assertEquals(StateRendering.VERBOSE, stateRendering)
            assertFalse(stateEventsWanted)
        }
        with(config(ExternalOtelConfig().apply { addLogExporter(FakeLogRecordExporter()) }, association)) {
            assertEquals(StateRendering.ASSOCIATION, stateRendering)
            assertTrue(stateEventsWanted)
        }

        // what the app asked for wins over what would be picked for it
        val asked = StateAssociation(NoStates, DeadProcessStateStamps(), StateRendering.ASSOCIATION)
        with(config(ExternalOtelConfig().apply { addSpanExporter(FakeSpanExporter()) }, asked)) {
            assertEquals(StateRendering.ASSOCIATION, stateRendering)
        }

        // and with the newer state model off none of it applies
        with(config(ExternalOtelConfig().apply { addLogExporter(FakeLogRecordExporter()) }, null)) {
            assertNull(stateRendering)
            assertFalse(stateEventsWanted)
        }
    }

    private object NoStates : StateSnapshotSource {
        override fun current(): StateSnapshot = StateSnapshot.EMPTY
        override fun at(timeMs: Long): StateSnapshot = StateSnapshot.EMPTY
        override fun numbered(sequence: Long): StateSnapshot? = null
    }

    private fun config(externalConfig: ExternalOtelConfig, stateAssociation: StateAssociation? = null) = OtelSdkConfig(
        spanRepository = SpanRepository(FakeErrorHandler()),
        logSink = LogSinkImpl(FakeErrorHandler()),
        sdkName = "sdk",
        sdkVersion = "1.0",
        appVersion = "2.5.1",
        packageName = "com.test.app",
        systemInfo = SystemInfo(),
        uuidSource = TestUuidSource(),
        externalExportDispatcher = immediateExportDispatcher(),
        externalConfig = externalConfig,
        stateAssociation = stateAssociation,
    )
}
