package io.embrace.android.embracesdk.internal.api

import io.embrace.android.embracesdk.annotation.InternalApi
import io.embrace.android.embracesdk.spans.TracingApi

/**
 * The full Embrace SDK API, as exposed by the Embrace object.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface SdkApi :
    LoggingApi,
    NetworkRequestApi,
    UserSessionApi,
    UserApi,
    TracingApi,
    EmbraceAndroidApi,
    SdkLifecycleApi,
    SdkStateApi,
    OTelApi,
    BreadcrumbApi,
    InstrumentationApi,
    ExperimentApi
