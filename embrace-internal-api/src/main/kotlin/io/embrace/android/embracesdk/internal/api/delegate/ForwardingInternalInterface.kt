package io.embrace.android.embracesdk.internal.api.delegate

import android.content.Context
import io.embrace.android.embracesdk.internal.EmbraceInternalInterface

internal class ForwardingInternalInterface(
    private val target: () -> EmbraceInternalInterface,
) : EmbraceInternalInterface {

    override fun isNetworkSpanForwardingEnabled(): Boolean = target().isNetworkSpanForwardingEnabled()

    override fun addEnvelopeResource(key: String, value: String) = target().addEnvelopeResource(key, value)

    override fun setHostedSdkVersion(version: String?) = target().setHostedSdkVersion(version)

    override fun setHostedPlatformVersion(version: String?) = target().setHostedPlatformVersion(version)

    override fun logUnhandledJsException(name: String, message: String, type: String?, stacktrace: String?) =
        target().logUnhandledJsException(name, message, type, stacktrace)

    override fun setJavaScriptBundleUrl(context: Context, url: String) = target().setJavaScriptBundleUrl(context, url)
}
