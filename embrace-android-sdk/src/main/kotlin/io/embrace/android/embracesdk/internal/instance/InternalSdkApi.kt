@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.instance

import io.embrace.android.embracesdk.api.BreadcrumbApi
import io.embrace.android.embracesdk.api.EmbraceAndroidApi
import io.embrace.android.embracesdk.api.ExperimentApi
import io.embrace.android.embracesdk.api.InstrumentationApi
import io.embrace.android.embracesdk.api.LoggingApi
import io.embrace.android.embracesdk.api.NetworkRequestApi
import io.embrace.android.embracesdk.api.OTelApi
import io.embrace.android.embracesdk.api.SdkApi
import io.embrace.android.embracesdk.api.SdkLifecycleApi
import io.embrace.android.embracesdk.api.SdkStateApi
import io.embrace.android.embracesdk.api.UserApi
import io.embrace.android.embracesdk.api.UserSessionApi
import io.embrace.android.embracesdk.internal.EmbraceInternalInterface
import io.embrace.android.embracesdk.spans.TracingApi

/**
 * The calls an SDK instance serves: everything on [SdkApi] except the [SdkLifecycleApi] calls, which [SdkStateHolder]
 * handles itself, plus the internal interface.
 */
internal interface InternalSdkApi :
    LoggingApi,
    NetworkRequestApi,
    UserSessionApi,
    UserApi,
    TracingApi,
    EmbraceAndroidApi,
    SdkStateApi,
    OTelApi,
    BreadcrumbApi,
    InstrumentationApi,
    ExperimentApi {

    /**
     * The internal interface that [io.embrace.android.embracesdk.internal.EmbraceInternalApi] forwards hosted SDK calls
     * to while this instance is the current one.
     */
    val internalInterface: EmbraceInternalInterface
}
