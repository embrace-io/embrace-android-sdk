package io.embrace.android.embracesdk.testcases.features.state.support

import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.worker.Worker
import io.embrace.android.embracesdk.testframework.OtelSdkMode
import io.embrace.android.embracesdk.testframework.SdkIntegrationTestRule
import io.embrace.android.embracesdk.testframework.actions.EmbraceSetupInterface

/**
 * Remote config under which state is captured through the ordered recorder.
 */
internal val RECORDER_ON = RemoteConfig(pctStateV2Enabled = 100.0f, pctMultiFilePersistenceEnabled = 100.0f)

internal const val STATE_PREFIX = "emb.app.state."

internal val INLINE_WORKERS = listOf(
    Worker.Background.SessionPersistenceWorker,
    Worker.Background.NonIoRegWorker,
    Worker.Background.IoRegWorker,
    Worker.Background.StateEventWorker,
)

/**
 * A rule for whole-SDK tests of the recorder, which only runs on the Kotlin OpenTelemetry SDK. The workers that write and
 * read session parts run inline unless a test holds one back.
 */
internal fun recorderTestRule(
    otelSdkMode: OtelSdkMode = OtelSdkMode.REGULAR,
    ownExporters: SdkIntegrationTestRule.OwnExporters = SdkIntegrationTestRule.OwnExporters.SPANS_AND_LOGS,
    simulatedSdkInt: Int? = null,
): SdkIntegrationTestRule = SdkIntegrationTestRule(
    otelSdkMode = otelSdkMode,
    embraceSetupInterfaceSupplier = {
        EmbraceSetupInterface(workersToFake = INLINE_WORKERS, simulatedSdkInt = simulatedSdkInt).apply {
            INLINE_WORKERS.forEach { getFakedWorkerExecutor(it).blockingMode = false }
        }
    },
    ownExporters = ownExporters,
)
