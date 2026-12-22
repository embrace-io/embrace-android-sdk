package io.embrace.android.embracesdk.internal

import org.junit.Assert.assertFalse
import org.junit.Test

internal class NoopEmbraceInternalInterfaceTest {

    @Test
    fun `check isNetworkSpanForwardingEnabled before SDK starts`() {
        assertFalse(NoopEmbraceInternalInterface.isNetworkSpanForwardingEnabled())
    }

    @Test
    fun `check no errors thrown when invoked`() {
        with(NoopEmbraceInternalInterface) {
            addEnvelopeResource("key", "value")
            setHostedSdkVersion("version")
            setHostedPlatformVersion("version")
            logUnhandledJsException("name", "message", "type", "stacktrace")
            setJavaScriptBundleUrl("url")
            startScreen("Home", 0L)
            stopScreen()
        }
    }
}
