@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.session.message

import io.embrace.android.embracesdk.fakes.FakeConfigService
import io.embrace.android.embracesdk.fakes.FakeLogEnvelopeSource
import io.embrace.android.embracesdk.fakes.FakeSessionIdsProvider
import io.embrace.android.embracesdk.fakes.FakeSessionPartEnvelopeSource
import io.embrace.android.embracesdk.fakes.FakeSessionPartPayloadSource
import io.embrace.android.embracesdk.fakes.OtelSdkMode
import io.embrace.android.embracesdk.fakes.injection.TestInitServices
import io.embrace.android.embracesdk.internal.arch.state.ProcessState
import io.embrace.android.embracesdk.internal.config.resolved.BackgroundActivityConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
internal class PayloadFactoryImplTest(
    private val otelSdkMode: OtelSdkMode,
) {

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes(): List<Array<Any>> = OtelSdkMode.parameters()
    }

    private lateinit var configService: FakeConfigService
    private lateinit var partPayloadSource: FakeSessionPartPayloadSource
    private lateinit var factory: PayloadFactoryImpl
    private val singleFilePersistence: () -> PersistenceConfig = { PersistenceConfig(multiFileEnabled = { false }) }

    @Before
    fun setUp() {
        val initServices = TestInitServices(otelSdkMode = otelSdkMode)
        configService = FakeConfigService(config = EmbraceConfig(persistence = singleFilePersistence))
        partPayloadSource = FakeSessionPartPayloadSource()
        val collator = PayloadMessageCollatorImpl(
            sessionPartEnvelopeSource = FakeSessionPartEnvelopeSource(partPayloadSource = partPayloadSource),
            currentSessionPartSpan = initServices.otelStack.currentSessionPartSpan,
            sessionIdsProvider = FakeSessionIdsProvider(),
        )
        factory = PayloadFactoryImpl(
            payloadMessageCollator = collator,
            logEnvelopeSource = FakeLogEnvelopeSource(),
            configService = configService,
            errorHandler = initServices.errorHandler,
        )
    }

    @Test
    fun `payload generated`() {
        val session = checkNotNull(factory.startPayloadWithState(ProcessState.Foreground, 0, false, { 1 }, { 1 }))
        checkNotNull(factory.endPayloadWithState(ProcessState.Foreground, 0, session))
    }

    @Test
    fun `verify expected payloads with ba enabled`() {
        configService.config = EmbraceConfig(
            backgroundActivity = { BackgroundActivityConfig(captureEnabled = { true }) },
            persistence = singleFilePersistence,
        )
        verifyPayloadWithState(state = ProcessState.Foreground, zygoteCreated = true, startNewSession = true)
        verifyPayloadWithState(state = ProcessState.Background, zygoteCreated = true, startNewSession = true)
        verifyPayloadWithManual()
    }

    @Test
    fun `verify expected payloads with ba disabled`() {
        configService.config = EmbraceConfig(
            backgroundActivity = { BackgroundActivityConfig(captureEnabled = { false }) },
            persistence = singleFilePersistence,
        )
        verifyPayloadWithState(state = ProcessState.Foreground, zygoteCreated = true, startNewSession = false)
        verifyPayloadWithState(state = ProcessState.Background, zygoteCreated = false, startNewSession = false)
        verifyPayloadWithManual()
    }

    @Test
    fun `no envelope is built when multi file persistence is enabled`() {
        configService.config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) })
        assertNull(factory.endPayloadWithState(ProcessState.Foreground, 0, newSessionPart()))
        assertNull(factory.endPayloadWithCrash(ProcessState.Foreground, 0, newSessionPart(), "crashId"))
        assertNull(factory.endSessionWithManual(0, newSessionPart()))
        assertEquals(0, partPayloadSource.payloadBuiltCount)
        assertEquals(3, partPayloadSource.endedWithoutPayloadCount)
    }

    @Test
    fun `an envelope is built when multi file persistence is disabled`() {
        assertNotNull(factory.endPayloadWithState(ProcessState.Foreground, 0, newSessionPart()))
        assertNotNull(factory.endPayloadWithCrash(ProcessState.Foreground, 0, newSessionPart(), "crashId"))
        assertNotNull(factory.endSessionWithManual(0, newSessionPart()))
        assertEquals(3, partPayloadSource.payloadBuiltCount)
        assertEquals(0, partPayloadSource.endedWithoutPayloadCount)
    }

    @Test
    fun `a periodic cache snapshot still builds an envelope when multi file persistence is enabled`() {
        configService.config = EmbraceConfig(persistence = { PersistenceConfig(multiFileEnabled = { true }) })
        assertNotNull(factory.snapshotPayload(ProcessState.Foreground, 0, newSessionPart()))
        assertEquals(1, partPayloadSource.payloadBuiltCount)
    }

    private fun newSessionPart() = checkNotNull(
        factory.startPayloadWithState(ProcessState.Foreground, 0, false, {
            1
        }, { 1 }),
    )

    private fun verifyPayloadWithState(state: ProcessState, zygoteCreated: Boolean, startNewSession: Boolean) {
        val zygote = factory.startPayloadWithState(state, 0, false, { 1 }, { 1 })
        if (zygoteCreated) {
            assertTrue(checkNotNull(zygote).sessionPartId.isNotBlank())
            assertNotNull(factory.endPayloadWithState(state, 0, zygote))
            assertEquals(startNewSession, partPayloadSource.lastStartNewSession)
        } else {
            assertNull(zygote)
        }
    }

    private fun verifyPayloadWithManual() {
        val zygote = checkNotNull(factory.startSessionWithManual(ProcessState.Foreground, 0, { 1 }, { 1 }))
        assertTrue(zygote.sessionPartId.isNotBlank())
        assertNotNull(factory.endSessionWithManual(0, zygote))
        assertEquals(true, partPayloadSource.lastStartNewSession)
    }
}
