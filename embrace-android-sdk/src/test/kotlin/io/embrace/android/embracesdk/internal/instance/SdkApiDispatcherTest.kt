package io.embrace.android.embracesdk.internal.instance

import android.app.Activity
import io.embrace.android.embracesdk.PropertyScope
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeSpanContext
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.FakeSpanProcessor
import io.embrace.android.embracesdk.internal.EmbraceInternalApi
import io.embrace.android.embracesdk.internal.InternalInterfaceApi
import io.embrace.android.embracesdk.internal.NoopInternalInterfaceApi
import io.embrace.android.embracesdk.internal.network.parent.NoopNetworkSpanParentToken
import io.embrace.android.embracesdk.internal.otel.spans.NoopEmbraceSdkSpan
import io.embrace.android.embracesdk.network.NetworkSpanParent
import io.embrace.android.embracesdk.spans.AutoTerminationMode
import io.embrace.android.embracesdk.spans.EmbraceSpan
import io.embrace.android.embracesdk.spans.EmbraceSpanEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy

internal class SdkApiDispatcherTest {

    private val calls = mutableListOf<String>()
    private lateinit var telemetryService: FakeInternalTelemetryService
    private lateinit var errorHandler: FakeErrorHandler
    private lateinit var sdk: SdkApiDispatcher

    @Before
    fun setUp() {
        telemetryService = FakeInternalTelemetryService()
        errorHandler = FakeErrorHandler(throwOnSdkError = false)
        sdk = SdkApiDispatcher(
            recordingSdkApi(calls),
            telemetryService,
            errorHandler,
            onStart = { calls += "onStart" },
            onDisable = { calls += "onDisable" },
        )
    }

    @Test
    fun `lifecycle calls do not reach the target`() {
        sdk.start(Activity())
        sdk.disable()
        assertEquals(listOf("onStart", "onDisable"), calls)
    }

    @Test
    fun `lifecycle callback exceptions are reported`() {
        val dispatcher = SdkApiDispatcher(
            recordingSdkApi(calls),
            telemetryService,
            errorHandler,
            onStart = { error("start failed") },
            onDisable = { error("disable failed") },
        )
        dispatcher.start(Activity())
        dispatcher.disable()
        assertEquals(
            listOf("start failed", "disable failed"),
            errorHandler.sdkErrorMessages.map { it.throwable?.message },
        )
    }

    @Test
    fun `calls reach the target`() {
        sdk.logInfo("message")
        sdk.setUserIdentifier("user")
        sdk.addUserSessionProperty("key", "value", PropertyScope.PERMANENT)
        assertEquals(listOf("logInfo/1", "setUserIdentifier/1", "addUserSessionProperty/3"), calls)
    }

    @Test
    fun `calls reach a replaced target`() {
        val replacementCalls = mutableListOf<String>()
        sdk.target = recordingSdkApi(replacementCalls)
        sdk.logInfo("message")
        assertEquals(emptyList<String>(), calls)
        assertEquals(listOf("logInfo/1"), replacementCalls)
    }

    @Test
    fun `members with default bodies are forwarded rather than expanded`() {
        val activity = Activity()
        sdk.trackExperiment("exp")
        sdk.untrackExperiment("exp")
        sdk.trackFeatureFlag("flag")
        sdk.untrackFeatureFlag("flag")
        sdk.addLoadTraceChildSpan(activity, "span", 1, 2)
        sdk.addStartupTraceChildSpan("span", 1, 2)
        assertEquals(
            listOf(
                "trackExperiment/3",
                "untrackExperiment/2",
                "trackFeatureFlag/3",
                "untrackFeatureFlag/2",
                "addLoadTraceChildSpan/4",
                "addStartupTraceChildSpan/3",
            ),
            calls,
        )
    }

    @Suppress("DEPRECATION")
    @Test
    fun `public api usage is recorded`() {
        sdk.logInfo("message")
        sdk.logException(RuntimeException())
        sdk.setUserIdentifier("user")
        sdk.endUserSession()
        sdk.trackExperiment("exp")
        sdk.trackExperiments(emptyList())
        sdk.untrackFeatureFlags(emptyList())
        sdk.deviceId
        sdk.applicationInitEnd()
        sdk.setNetworkSpanParent(NoopEmbraceSdkSpan)
        sdk.setNetworkSpanParent(FakeSpanContext())
        sdk.clearNetworkSpanParent(NoopNetworkSpanParentToken)
        sdk.setNetworkSpanParentProvider { NetworkSpanParent.USE_DEFAULT }
        sdk.lastRunEndState
        sdk.applicationInitStart()
        sdk.createSpan("span")
        sdk.startSpan("span")
        sdk.recordSpan("span") {}
        sdk.recordCompletedSpan("span", 1, 2)
        sdk.getSpan("id")
        sdk.createExperiment("exp")
        sdk.createFeatureFlag("flag")
        sdk.getOpenTelemetryKotlin()
        sdk.addSpanExporter(FakeSpanExporter())
        sdk.addSpanProcessor(FakeSpanProcessor())
        sdk.addLogRecordExporter(FakeLogRecordExporter())
        sdk.addLogRecordProcessor(FakeLogRecordProcessor())
        sdk.setResourceAttribute("key", "value")
        sdk.generateW3cTraceparent()
        assertEquals(
            listOf(
                "log_message",
                "log_message",
                "set_user_identifier",
                "end_session",
                "track_experiment",
                "track_experiment",
                "untrack_feature_flag",
                "get_device_id",
                "application_init_end",
                "set_network_span_parent",
                "set_network_span_parent",
                "clear_network_span_parent",
                "set_network_span_parent_provider",
                "get_last_run_end_state",
                "application_init_start",
                "create_span",
                "start_span",
                "record_span",
                "record_completed_span",
                "get_span",
                "create_experiment",
                "create_feature_flag",
                "get_opentelemetry_kotlin",
                "add_span_exporter",
                "add_span_processor",
                "add_log_record_exporter",
                "add_log_record_processor",
                "set_resource_attribute",
                "generate_w3c_traceparent",
            ),
            telemetryService.apiCalls,
        )
    }

    @Test
    fun `untracked apis do not record usage`() {
        sdk.start(Activity())
        sdk.isStarted
        sdk.getSdkCurrentTimeMs()
        sdk.disable()
        assertEquals(emptyList<String>(), telemetryService.apiCalls)
    }

    @Test
    fun `sdk exceptions are reported and a fallback is returned`() {
        sdk.target = throwingSdkApi()
        sdk.logInfo("message")
        assertFalse(sdk.startView("view"))
        assertSame(NoopEmbraceSdkSpan, sdk.startSpan("span"))
        assertEquals("", sdk.deviceId)
        assertSame(NoopNetworkSpanParentToken, sdk.setNetworkSpanParent(NoopEmbraceSdkSpan))
        assertSame(NoopNetworkSpanParentToken, sdk.setNetworkSpanParent(FakeSpanContext()))
        assertEquals(6, errorHandler.sdkErrorMessages.size)
    }

    @Test
    fun `internal interface api follows the target`() {
        assertSame(sdk.target, EmbraceInternalApi.internalInterfaceApi)
        val replacement = recordingSdkApi(mutableListOf())
        sdk.target = replacement
        assertSame(replacement, EmbraceInternalApi.internalInterfaceApi)
    }

    @Test
    fun `user code runs when recordSpan throws before invoking it`() {
        sdk.target = throwingSdkApi()
        assertEquals("result", sdk.recordSpan("span") { "result" })
        assertEquals(1, errorHandler.sdkErrorMessages.size)
    }

    @Test
    fun `user code does not run twice when recordSpan throws after invoking it`() {
        var invocations = 0
        sdk.target = RecordSpanSdkApi { code -> code().also { error("sdk failure") } }
        val result = sdk.recordSpan("span") {
            invocations++
            "result"
        }
        assertEquals("result", result)
        assertEquals(1, invocations)
        assertEquals("sdk failure", errorHandler.sdkErrorMessages.single().throwable?.message)
    }

    @Test
    fun `user code exceptions propagate from recordSpan`() {
        sdk.target = RecordSpanSdkApi { code -> code() }
        val exc = IllegalArgumentException("user failure")
        assertSame(exc, assertThrows(IllegalArgumentException::class.java) { sdk.recordSpan("span") { throw exc } })
        assertEquals(emptyList<FakeErrorHandler.LogMessage>(), errorHandler.sdkErrorMessages)
    }

    private class RecordSpanSdkApi(
        private val impl: (() -> Any?) -> Any?,
    ) : SdkInstance by throwingSdkApi() {
        @Suppress("UNCHECKED_CAST")
        override fun <T> recordSpan(
            name: String,
            parent: EmbraceSpan?,
            attributes: Map<String, String>,
            events: List<EmbraceSpanEvent>,
            autoTerminationMode: AutoTerminationMode,
            code: () -> T,
        ): T = impl(code) as T
    }
}

private fun throwingSdkApi(): SdkInstance = Proxy.newProxyInstance(
    SdkInstance::class.java.classLoader,
    arrayOf(SdkInstance::class.java),
) { _, method, _ ->
    throw IllegalStateException(method.name)
} as SdkInstance

/**
 * An [SdkInstance] that records each call as `name/argumentCount`, so that overloads are told apart. Internal
 * interfaces are served by [NoopInternalInterfaceApi].
 */
internal fun recordingSdkApi(calls: MutableList<String>, prefix: String = ""): SdkInstance = Proxy.newProxyInstance(
    SdkInstance::class.java.classLoader,
    arrayOf(SdkInstance::class.java),
) { _, method, _ ->
    calls += "$prefix${method.name}/${method.parameterCount}"
    when {
        method.declaringClass == InternalInterfaceApi::class.java -> method.invoke(NoopInternalInterfaceApi)
        method.returnType == Boolean::class.javaPrimitiveType -> false
        else -> null
    }
} as SdkInstance
