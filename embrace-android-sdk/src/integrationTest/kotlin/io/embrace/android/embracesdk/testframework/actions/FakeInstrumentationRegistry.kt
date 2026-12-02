package io.embrace.android.embracesdk.testframework.actions

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.InstrumentationProvider
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistry

internal class FakeInstrumentationRegistry(
    private val impl: InstrumentationRegistry,
) : InstrumentationRegistry by impl {

    /**
     * What the SDK handed its instrumentation as it loaded it, kept so that a test can build a data source of its own.
     */
    lateinit var args: InstrumentationArgs
        private set

    override fun loadInstrumentations(instrumentationProviders: Iterable<InstrumentationProvider>, args: InstrumentationArgs) {
        this.args = args
        impl.loadInstrumentations(instrumentationProviders, args)
    }
}
