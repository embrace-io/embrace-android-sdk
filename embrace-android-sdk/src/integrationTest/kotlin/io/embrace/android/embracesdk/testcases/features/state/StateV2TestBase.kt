package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface
import org.junit.Rule

/**
 * Shared setup for v2 integration tests: Kotlin OTel, multi-file part storage, persistence, delivery and replay workers that run
 * tasks immediately, and the v2 flag enabled by default.
 */
internal abstract class StateV2TestBase {

    @Rule
    @JvmField
    val testRule: SdkIntegrationTestRule = SdkIntegrationTestRule(OtelSdkMode.REGULAR) {
        EmbraceSetupInterface(workersToFake = FAKED_WORKERS).apply {
            FAKED_WORKERS.forEach { getFakedWorkerExecutor(it).blockingMode = false }
        }
    }

    /**
     * The test state of [TestV2StateDataSource], which exists only while v2 runs.
     */
    protected fun EmbraceActionInterface.testV2State(): TestV2StateDataSource = findDataSource()

    /**
     * Reports [value] for the test state at the current SDK clock time.
     */
    protected fun EmbraceActionInterface.reportTestV2(
        value: String,
        attributes: Map<String, String> = emptyMap(),
        droppedChanges: Int = 0,
    ) {
        testV2State().onStateChange(value, clock.now(), attributes, droppedChanges)
    }

    companion object {
        val FAKED_WORKERS: List<Worker.Background> = listOf(
            Worker.Background.SessionPersistenceWorker,
            Worker.Background.PeriodicCacheWorker,
            Worker.Background.NonIoRegWorker,
            Worker.Background.IoRegWorker,
            Worker.Background.StateReplayWorker,
        )

        /** Remote configuration that turns v2 on, with every switch it needs. */
        val V2_ON: RemoteConfig = RemoteConfig(
            pctMultiFilePersistenceEnabled = 100f,
            pctStateCaptureV2Enabled = 100f,
        )

        /** Remote configuration with v2 off and everything else as [V2_ON] has it. */
        val V2_OFF: RemoteConfig = V2_ON.copy(pctStateCaptureV2Enabled = 0f)

        /** Local configuration that captures the network's state. */
        val NETWORK_CAPTURED: FakeInstrumentedConfig = FakeInstrumentedConfig(
            enabledFeatures = FakeEnabledFeatureConfig(networkConnectivityCapture = true),
        )
    }
}
