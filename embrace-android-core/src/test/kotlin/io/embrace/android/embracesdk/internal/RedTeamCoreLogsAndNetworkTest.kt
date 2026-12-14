// Target path: embrace-android-core/src/test/kotlin/io/embrace/android/embracesdk/internal/RedTeamCoreLogsAndNetworkTest.kt
// Run command: ./gradlew :embrace-android-core:testDebugUnitTest --tests "io.embrace.android.embracesdk.internal.RedTeamCoreLogsAndNetworkTest"
package io.embrace.android.embracesdk.internal

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeDevice
import io.embrace.android.embracesdk.fakes.FakeEmbraceSdkSpan
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.fakes.FakeSpanService
import io.embrace.android.embracesdk.fakes.FakeTelemetryDestination
import io.embrace.android.embracesdk.internal.arch.datasource.LogSeverity
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.Log
import io.embrace.android.embracesdk.internal.capture.metadata.AppEnvironment
import io.embrace.android.embracesdk.internal.envelope.resource.EnvelopeResourceSourceImpl
import io.embrace.android.embracesdk.internal.envelope.resource.InstallSource
import io.embrace.android.embracesdk.internal.injection.createHostedSdkVersionInfo
import io.embrace.android.embracesdk.internal.logs.LogLimitingServiceImpl
import io.embrace.android.embracesdk.internal.logs.LogServiceImpl
import io.embrace.android.embracesdk.internal.network.parent.NetworkSpanParentServiceImpl
import io.embrace.android.embracesdk.internal.otel.spans.toEmbraceSpanContext
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.store.HostedBuildId
import io.embrace.android.embracesdk.internal.store.PersistedSdkState
import io.opentelemetry.kotlin.attributes.AnyValue
import io.opentelemetry.kotlin.tracing.createSpanContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

internal class RedTeamCoreLogsAndNetworkTest {

    // Finding 8 / C7 case 2.10: NetworkSpanParentServiceImpl rejects remote context matching stopped local spanId under another traceId
    @Test
    fun `C7_2_10 network span parent accepts remote context even when stopped local span shares spanId under another traceId`() {
        val spanService = FakeSpanService()
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val telemetryService = FakeInternalTelemetryService()
        val service = NetworkSpanParentServiceImpl(spanService, errorHandler, telemetryService, Long.MAX_VALUE) { "session-1" }

        val stoppedLocal = FakeEmbraceSdkSpan.stopped()
        spanService.addKnownSpan(stoppedLocal)

        val differentTraceId = "11111111111111111111111111111111"
        assertNotEquals(differentTraceId, stoppedLocal.traceId)
        val remote = createSpanContext(differentTraceId, stoppedLocal.spanId) {
            isRemote = true
            isSampled = true
        }.toEmbraceSpanContext()

        service.set(remote)
        assertNotNull("Valid remote context under another traceId should not be rejected", service.currentParent())
        assertEquals(differentTraceId, service.currentParent()?.traceId)
        assertEquals(stoppedLocal.spanId, service.currentParent()?.spanId)
    }

    // Finding 11 / C8 case 3.L6: LogServiceImpl replaces AnyValue / List.of / subList with "not serializable" and does not copy ByteArray
    @Test
    fun `C8_3_L6 LogServiceImpl preserves typed non-Serializable attributes and copies mutable ByteArray`() {
        val destination = FakeTelemetryDestination()
        val configService = FakeConfigService()
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val logService = LogServiceImpl(
            destination = destination,
            configService = configService,
            logLimitingService = LogLimitingServiceImpl(configService),
            telemetryService = FakeInternalTelemetryService(),
            errorHandler = errorHandler,
        )

        val bytes = byteArrayOf(1, 2, 3)
        val subList = mutableListOf("a", "b", "c").subList(0, 2)
        val anyValue = AnyValue.StringValue("hello")
        logService.log(
            message = "msg",
            severity = LogSeverity.Info,
            attributes = mapOf(
                "immutableList" to java.util.List.of("x", "y"),
                "subList" to subList,
                "anyValue" to anyValue,
                "bytes" to bytes,
            ),
            schemaProvider = ::Log,
        )
        bytes[0] = 99

        val attrs = destination.logEvents.single().schemaType.attributes()
        assertNotEquals("not serializable", attrs["immutableList"])
        assertNotEquals("not serializable", attrs["subList"])
        assertNotEquals("not serializable", attrs["anyValue"])
        assertArrayEquals(byteArrayOf(1, 2, 3), attrs["bytes"] as? ByteArray)
    }

    // Finding 11 / C8 case 3.L6: null attribute value in OTel-only mode drops all log attributes
    @Test
    fun `C8_3_L6 LogServiceImpl in OTel-only mode drops only null entries rather than all attributes`() {
        val destination = FakeTelemetryDestination()
        val configService = FakeConfigService(onlyUsingOtelExporters = true)
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val logService = LogServiceImpl(
            destination = destination,
            configService = configService,
            logLimitingService = LogLimitingServiceImpl(configService),
            telemetryService = FakeInternalTelemetryService(),
            errorHandler = errorHandler,
        )

        @Suppress("UNCHECKED_CAST")
        val attrsWithNull = mapOf<String, Any?>("ok" to "value", "bad" to null) as Map<String, Any>
        logService.log("msg", LogSeverity.Info, attrsWithNull, ::Log)

        val attrs = destination.logEvents.single().schemaType.attributes()
        assertEquals("value", attrs["ok"])
    }

    // Finding 19 / F4 #5239: empty unity_build_id or javascript_patch_number overwrites persisted build ID
    @Test
    fun `F4_5239 empty unity_build_id should not overwrite previously persisted hosted build ID`() {
        val errorHandler = FakeErrorHandler(throwOnSdkError = false)
        val stateStore = FakePersistedSdkStateStore(
            PersistedSdkState(
                deviceId = "dev",
                installTimestampMs = 0L,
                hostedBuildId = HostedBuildId(HostedBuildId.KEY_UNITY_BUILD_ID, "guid-123"),
            ),
        )
        val hosted = createHostedSdkVersionInfo(AppFramework.Unity, stateStore, errorHandler)
        val source = EnvelopeResourceSourceImpl(
            configService = FakeConfigService(),
            hosted = hosted,
            stateStore = stateStore,
            environment = AppEnvironment.Environment.Prod,
            device = FakeDevice(),
            versionName = "10.0.0",
            versionCode = 100,
            rnBundleIdProvider = { null },
            installSourceProvider = { InstallSource(null, null, 0) },
            useKotlinSdkProvider = { true },
            errorHandler = errorHandler,
        )

        source.add(HostedBuildId.KEY_UNITY_BUILD_ID, "")
        assertEquals("guid-123", stateStore.snapshot().hostedBuildId?.value)
        assertEquals("guid-123", source.getEnvelopeResource().extras[HostedBuildId.KEY_UNITY_BUILD_ID])
    }
}
