package io.embrace.android.embracesdk.internal.api.delegate

import android.content.Context
import io.embrace.android.embracesdk.internal.EmbraceInternalInterface
import io.embrace.android.embracesdk.internal.InternalInterfaceApi
import io.embrace.android.embracesdk.internal.ReactNativeInternalInterface
import io.embrace.android.embracesdk.internal.UnityInternalInterface

internal class ForwardingInternalInterface(
    private val target: () -> InternalInterfaceApi,
) : EmbraceInternalInterface,
    ReactNativeInternalInterface,
    UnityInternalInterface {

    override fun isNetworkSpanForwardingEnabled(): Boolean =
        target().internalInterface.isNetworkSpanForwardingEnabled()

    override fun addEnvelopeResource(key: String, value: String) =
        target().internalInterface.addEnvelopeResource(key, value)

    override fun setHostedSdkVersion(version: String?) =
        target().internalInterface.setHostedSdkVersion(version)

    override fun setHostedPlatformVersion(version: String?) =
        target().internalInterface.setHostedPlatformVersion(version)

    override fun logUnhandledJsException(name: String, message: String, type: String?, stacktrace: String?) =
        target().reactNativeInternalInterface.logUnhandledJsException(name, message, type, stacktrace)

    override fun setJavaScriptPatchNumber(number: String?) =
        target().reactNativeInternalInterface.setJavaScriptPatchNumber(number)

    override fun setJavaScriptBundleUrl(context: Context, url: String) =
        target().reactNativeInternalInterface.setJavaScriptBundleUrl(context, url)

    override fun setUnityBuildGuid(buildGuid: String?) =
        target().unityInternalInterface.setUnityBuildGuid(buildGuid)
}
