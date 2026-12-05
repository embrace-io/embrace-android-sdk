package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateInstrumentationProvider

/**
 * Registers [TestV2StateDataSource] in every integration test, where state capture v2 runs and nowhere else, so that the tests of
 * state capture v1 see the states they always did.
 */
internal class TestV2StateProvider : StateInstrumentationProvider<TestV2StateDataSource, String>(
    configGate = { configService.stateCaptureV2Enabled },
) {
    override fun factoryProvider(args: InstrumentationArgs): () -> TestV2StateDataSource = { TestV2StateDataSource(args) }
}
