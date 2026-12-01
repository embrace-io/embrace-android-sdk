package io.embrace.android.embracesdk.internal.api.delegate

import android.content.Context
import io.embrace.android.embracesdk.internal.EmbraceInternalInterface
import io.embrace.android.embracesdk.internal.ReactNativeInternalInterface
import io.embrace.android.embracesdk.internal.UnityInternalInterface

internal object NoopHostedSdkInternalInterface :
    EmbraceInternalInterface,
    ReactNativeInternalInterface,
    UnityInternalInterface {

    override fun isNetworkSpanForwardingEnabled(): Boolean = false

    override fun addEnvelopeResource(key: String, value: String) {}

    override fun setHostedSdkVersion(version: String?) {}

    override fun setHostedPlatformVersion(version: String?) {}

    override fun logUnhandledJsException(name: String, message: String, type: String?, stacktrace: String?) {}

    override fun setJavaScriptPatchNumber(number: String?) {}

    override fun setJavaScriptBundleUrl(context: Context, url: String) {}

    override fun setUnityBuildGuid(buildGuid: String?) {}
}
