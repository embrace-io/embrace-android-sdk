package io.embrace.android.embracesdk.internal

import android.content.Context

object NoopEmbraceInternalInterface : EmbraceInternalInterface {

    override fun isNetworkSpanForwardingEnabled(): Boolean = false

    override fun addEnvelopeResource(key: String, value: String) {}

    override fun setHostedSdkVersion(version: String?) {}

    override fun setHostedPlatformVersion(version: String?) {}

    override fun logUnhandledJsException(name: String, message: String, type: String?, stacktrace: String?) {}

    override fun setJavaScriptBundleUrl(context: Context, url: String) {}
}
