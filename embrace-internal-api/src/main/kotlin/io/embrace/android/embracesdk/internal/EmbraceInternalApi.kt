package io.embrace.android.embracesdk.internal

import io.embrace.android.embracesdk.annotation.InternalApi
import io.embrace.android.embracesdk.internal.api.delegate.ForwardingInternalInterface

/**
 * Provides access to internal Embrace SDK APIs. This is intended for use by Embrace's SDKs only and is subject
 * to breaking changes without warning.
 */
object EmbraceInternalApi {

    /**
     * The [EmbraceInternalInterface] that calls are delegated to. It is a no-op unless the SDK is started.
     */
    @Volatile
    @set:InternalApi
    var delegate: EmbraceInternalInterface = NoopEmbraceInternalInterface

    /**
     * The internal interface that hosted SDKs use as their sole source of communication with the Android SDK. Calls
     * always reach the current [delegate], so it is safe to hold onto.
     */
    val internalInterface: EmbraceInternalInterface = ForwardingInternalInterface { delegate }
}
