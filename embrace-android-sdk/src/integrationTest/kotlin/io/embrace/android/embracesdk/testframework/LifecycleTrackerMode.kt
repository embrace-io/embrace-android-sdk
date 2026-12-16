package io.embrace.android.embracesdk.testframework

import io.embrace.android.embracesdk.fakes.config.FakeEnabledFeatureConfig
import io.embrace.android.embracesdk.fakes.config.FakeInstrumentedConfig

/**
 * The process lifecycle tracker an integration test runs against.
 */
internal enum class LifecycleTrackerMode {

    /**
     * ActivityProcessLifecycleTracker, driven by real activity callbacks.
     */
    ACTIVITY,

    /**
     * AndroidxProcessLifecycleTracker, driven by a fake lifecycle owner.
     */
    ANDROIDX,
    ;

    /**
     * Returns a copy of the config that selects this tracker locally.
     */
    fun applyTo(config: FakeInstrumentedConfig): FakeInstrumentedConfig = with(config.enabledFeatures) {
        config.copy(
            enabledFeatures = FakeEnabledFeatureConfig(
                base = this,
                hucLiteInstrumentation = isHucLiteInstrumentationEnabled(),
                activityProcessLifecycleTracker = this@LifecycleTrackerMode == ACTIVITY,
            ),
        )
    }
}
