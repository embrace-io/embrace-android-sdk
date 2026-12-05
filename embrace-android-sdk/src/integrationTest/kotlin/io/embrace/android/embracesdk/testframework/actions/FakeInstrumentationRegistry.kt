package io.embrace.android.embracesdk.testframework.actions

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.InstrumentationProvider
import io.embrace.android.embracesdk.internal.arch.InstrumentationRegistry

internal class FakeInstrumentationRegistry(
    private val impl: InstrumentationRegistry,
) : InstrumentationRegistry by impl {

    /**
     * What the SDK gave the instrumentation it loaded, with which a test can make a data source of its own.
     */
    lateinit var instrumentationArgs: InstrumentationArgs
        private set

    override fun loadInstrumentations(instrumentationProviders: Iterable<InstrumentationProvider>, args: InstrumentationArgs) {
        instrumentationArgs = args
        impl.loadInstrumentations(instrumentationProviders, args)
    }
}
