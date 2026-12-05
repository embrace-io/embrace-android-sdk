package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.EmbraceInternalInterface
import io.embrace.android.embracesdk.network.EmbraceNetworkRequest

class FakeEmbraceInternalInterface(
    var networkSpanForwardingEnabled: Boolean = false,
) : EmbraceInternalInterface {

    var networkRequests: MutableList<EmbraceNetworkRequest> = mutableListOf()

    override fun isNetworkSpanForwardingEnabled(): Boolean = networkSpanForwardingEnabled

    override fun addEnvelopeResource(key: String, value: String) {
    }

    override fun setHostedSdkVersion(version: String?) {
    }

    override fun setHostedPlatformVersion(version: String?) {
    }

    val reportedStates: MutableList<Triple<String?, String?, Long>> = mutableListOf()

    override fun reportState(name: String?, value: String?, timestampMs: Long) {
        reportedStates.add(Triple(name, value, timestampMs))
    }
}
