@file:Suppress("DEPRECATION")

package io.embrace.android.embracesdk.internal.api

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

@Deprecated("Use BreadcrumbApi in io.embrace.android.embracesdk.api instead.", ReplaceWith("BreadcrumbApi"))
public typealias BreadcrumbApi = BreadcrumbApi

@Deprecated("Its members moved to InstrumentationApi.", ReplaceWith("InstrumentationApi"))
public typealias EmbraceAndroidApi = EmbraceAndroidApi

@Deprecated("Use ExperimentApi in io.embrace.android.embracesdk.api instead.", ReplaceWith("ExperimentApi"))
public typealias ExperimentApi = ExperimentApi

@Deprecated("Use InstrumentationApi in io.embrace.android.embracesdk.api instead.", ReplaceWith("InstrumentationApi"))
public typealias InstrumentationApi = InstrumentationApi

@Deprecated("Use LoggingApi in io.embrace.android.embracesdk.api instead.", ReplaceWith("LoggingApi"))
public typealias LogsApi = LoggingApi

@Deprecated("Use NetworkRequestApi in io.embrace.android.embracesdk.api instead.", ReplaceWith("NetworkRequestApi"))
public typealias NetworkRequestApi = NetworkRequestApi

@Deprecated("Use OTelApi in io.embrace.android.embracesdk.api instead.", ReplaceWith("OTelApi"))
public typealias OTelApi = OTelApi

@Deprecated("Use SdkApi in io.embrace.android.embracesdk.api instead.", ReplaceWith("SdkApi"))
public typealias SdkApi = SdkApi

@Deprecated("Use SdkLifecycleApi in io.embrace.android.embracesdk.api instead.", ReplaceWith("SdkLifecycleApi"))
public typealias SdkLifecycleApi = SdkLifecycleApi

@Deprecated("Use SdkStateApi in io.embrace.android.embracesdk.api instead.", ReplaceWith("SdkStateApi"))
public typealias SdkStateApi = SdkStateApi

@Deprecated("Use UserApi in io.embrace.android.embracesdk.api instead.", ReplaceWith("UserApi"))
public typealias UserApi = UserApi

@Deprecated("Use UserSessionApi in io.embrace.android.embracesdk.api instead.", ReplaceWith("UserSessionApi"))
public typealias UserSessionApi = UserSessionApi
