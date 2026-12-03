package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.config.remote.OtelKotlinSdkConfig
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig
import io.embrace.android.embracesdk.internal.config.resolved.AutoDataCaptureConfig
import io.embrace.android.embracesdk.internal.config.resolved.EmbraceConfig
import io.embrace.android.embracesdk.internal.config.resolved.PersistenceConfig

/**
 * A [FakeConfigService] on which states are recorded through the state recorder: its own switch is on, and so is
 * everything it depends on.
 */
fun createStateV2ConfigService(): FakeConfigService = FakeConfigService(
    config = EmbraceConfig(
        persistence = { PersistenceConfig(multiFileEnabled = { true }) },
        autoDataCapture = { AutoDataCaptureConfig(stateCaptureV2Enabled = { true }) },
    ),
    otelBehavior = createOtelBehavior(remoteCfg = RemoteConfig(otelKotlinSdkConfig = OtelKotlinSdkConfig(pctEnabled = 100f))),
)
