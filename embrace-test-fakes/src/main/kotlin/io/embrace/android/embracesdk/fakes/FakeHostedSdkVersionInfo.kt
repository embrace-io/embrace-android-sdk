package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.envelope.metadata.HostedSdkVersionEditor
import io.embrace.android.embracesdk.internal.envelope.metadata.HostedSdkVersionInfo

class FakeHostedSdkVersionInfo : HostedSdkVersionInfo {
    override var hostedSdkVersion: String? = null
    override var hostedPlatformVersion: String? = null
    override var javaScriptPatchNumber: String? = null

    override fun update(action: HostedSdkVersionEditor.() -> Unit) {
        val editor = HostedSdkVersionEditor(hostedSdkVersion, hostedPlatformVersion, javaScriptPatchNumber)
            .apply(action)
        hostedSdkVersion = editor.hostedSdkVersion
        hostedPlatformVersion = editor.hostedPlatformVersion
        javaScriptPatchNumber = editor.javaScriptPatchNumber
    }
}
