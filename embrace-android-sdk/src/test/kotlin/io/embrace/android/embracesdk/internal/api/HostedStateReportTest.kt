package io.embrace.android.embracesdk.internal.api

import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeEnvelopeResourceSource
import io.embrace.android.embracesdk.fakes.FakeErrorHandler
import io.embrace.android.embracesdk.fakes.FakeInternalTelemetryService
import io.embrace.android.embracesdk.fakes.FakePersistedSdkStateStore
import io.embrace.android.embracesdk.fakes.unimplemented
import io.embrace.android.embracesdk.internal.EmbraceInternalInterface
import io.embrace.android.embracesdk.internal.api.delegate.HostedSdkInternalInterfaceImpl
import io.embrace.android.embracesdk.internal.injection.createHostedSdkVersionInfo
import io.embrace.android.embracesdk.internal.payload.AppFramework
import io.embrace.android.embracesdk.internal.state.StateCount
import io.embrace.android.embracesdk.internal.state.model.HostedStateReceiver
import io.embrace.android.embracesdk.internal.state.model.StateDeclaration
import io.embrace.android.embracesdk.internal.state.recorder.StateRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A hosted SDK's report of a state's value, made through the internal interface.
 */
internal class HostedStateReportTest {

    private val telemetry = FakeInternalTelemetryService()
    private val errorHandler = FakeErrorHandler(throwOnSdkError = false)
    private val reports = mutableListOf<Pair<String, Long>>()
    private val recorder = StateRecorder(
        clock = FakeClock(),
        processIdentifier = { "process" },
        telemetry = telemetry,
        replay = null,
        globalChangeLimit = StateRecorder.GLOBAL_CHANGE_LIMIT,
    ).apply {
        onDeclaration(declaration("screen", HostedStateReceiver { text, timestampMs -> reports.add(text to timestampMs) }))
        onDeclaration(declaration("network", hostedReports = null))
    }

    @Test
    fun `a report goes to whichever data source owns the named state`() {
        internalInterface(recorder).reportState("screen", "checkout", 1234L)

        assertEquals(listOf("checkout" to 1234L), reports)
        assertEquals(listOf("report_state"), telemetry.apiCalls)
        assertTrue(telemetry.appliedLimits.isEmpty())
    }

    @Test
    fun `a null value reaches the state's data source as an empty text`() {
        internalInterface(recorder).reportState("screen", null, 1234L)

        assertEquals(listOf("" to 1234L), reports)
    }

    @Test
    fun `a report naming a state closed to hosted reports, or an undeclared one, is discarded and counted`() {
        val internalInterface = internalInterface(recorder)

        internalInterface.reportState("network", "wifi", 1L)
        internalInterface.reportState("no-such-state", "value", 2L)
        internalInterface.reportState(null, "value", 3L)
        internalInterface.reportState("", "", 4L)

        assertTrue(reports.isEmpty())
        assertEquals(List(4) { StateCount.UNDECLARED_UPDATE.telemetryName }, telemetry.appliedLimits.map { it.first })
        // each call is a use of the interface, whatever becomes of its report
        assertEquals(List(4) { "report_state" }, telemetry.apiCalls)
        assertTrue(errorHandler.sdkErrorMessages.isEmpty())
    }

    @Test
    fun `with the journal off a report is a no-op that the interface's usage tally leaves out`() {
        internalInterface(stateRecorder = null).reportState("screen", "checkout", 1234L)

        assertTrue(reports.isEmpty())
        assertTrue(telemetry.apiCalls.isEmpty())
        assertTrue(telemetry.appliedLimits.isEmpty())
    }

    private fun declaration(name: String, hostedReports: HostedStateReceiver?) =
        StateDeclaration(name = name, changeLimit = 100, attributeKeys = emptyList(), hostedReports = hostedReports)

    private fun internalInterface(stateRecorder: StateRecorder?): EmbraceInternalInterface = HostedSdkInternalInterfaceImpl(
        logsApi = unimplemented(),
        configService = FakeConfigService(),
        resourceSource = FakeEnvelopeResourceSource(),
        instrumentationRegistry = unimplemented(),
        serializer = unimplemented(),
        rnBundleIdTracker = lazy { error("unused") },
        hostedSdkVersionInfo = createHostedSdkVersionInfo(AppFramework.FLUTTER, FakePersistedSdkStateStore(), errorHandler),
        errorHandler = errorHandler,
        telemetryService = telemetry,
        stateRecorder = stateRecorder,
    )
}
