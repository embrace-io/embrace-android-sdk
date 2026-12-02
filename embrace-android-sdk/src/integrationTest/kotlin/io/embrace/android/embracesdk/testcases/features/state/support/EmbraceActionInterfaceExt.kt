package io.embrace.android.embracesdk.testcases.features.state.support

import io.embrace.android.embracesdk.fakes.TestStateDataSource
import io.embrace.android.embracesdk.testframework.actions.EmbraceActionInterface

internal fun EmbraceActionInterface.setTestState(value: String) {
    clock.tick(1)
    findDataSource<TestStateDataSource>().onStateChange(value, clock.now())
}
