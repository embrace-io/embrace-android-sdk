package io.embrace.android.embracesdk.api

import io.embrace.android.embracesdk.annotation.InternalApi

/**
 * Formerly declared Android-only functions. Its members moved to [InstrumentationApi].
 */
@Deprecated("Its members moved to InstrumentationApi.", ReplaceWith("InstrumentationApi"))
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface EmbraceAndroidApi
