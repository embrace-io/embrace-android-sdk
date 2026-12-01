package io.embrace.android.embracesdk.testframework

import io.embrace.android.embracesdk.fakes.PersistenceMode
import io.embrace.android.embracesdk.internal.config.remote.RemoteConfig

internal fun PersistenceMode?.applyTo(config: RemoteConfig): RemoteConfig {
    this ?: return config
    check(config.pctMultiFilePersistenceEnabled == null) {
        "RemoteConfig must not set pctMultiFilePersistenceEnabled because SdkIntegrationTestRule sets it from PersistenceMode."
    }
    return config.copy(pctMultiFilePersistenceEnabled = pctEnabled)
}
