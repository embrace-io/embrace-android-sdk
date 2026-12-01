package io.embrace.android.embracesdk.fakes

import android.content.Context
import io.embrace.android.embracesdk.internal.EmbraceInternalInterface

class FakeEmbraceInternalInterface(
    var networkSpanForwardingEnabled: Boolean = false,
) : EmbraceInternalInterface {

    override fun isNetworkSpanForwardingEnabled(): Boolean = networkSpanForwardingEnabled

    override fun addEnvelopeResource(key: String, value: String) {
    }

    override fun setHostedSdkVersion(version: String?) {
    }

    override fun setHostedPlatformVersion(version: String?) {
    }

    override fun logUnhandledJsException(name: String, message: String, type: String?, stacktrace: String?) {
    }

    override fun setJavaScriptBundleUrl(context: Context, url: String) {
    }
}
