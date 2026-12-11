package io.embrace.android.embracesdk.internal.otel

import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkFactory
import io.embrace.android.embracesdk.internal.otel.sdk.selectOtelSdkFactory
import io.embrace.android.embracesdk.internal.otel.spans.createContext
import io.embrace.android.embracesdk.internal.otel.spans.getEmbraceSpan
import io.opentelemetry.kotlin.Clock
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.context.CurrentContextStorage
import io.opentelemetry.kotlin.context.currentContext
import io.opentelemetry.kotlin.error.NoopSdkErrorHandler
import io.opentelemetry.kotlin.error.SdkErrorHandler
import io.opentelemetry.kotlin.init.LoggerProviderConfigDsl
import io.opentelemetry.kotlin.init.TracerProviderConfigDsl

internal fun createSdkOtelInstance(
    useKotlinSdk: Boolean,
    sdkFactories: List<OtelSdkFactory>,
    tracerProvider: TracerProviderConfigDsl.() -> Unit = {},
    loggerProvider: LoggerProviderConfigDsl.() -> Unit = {},
    clock: Clock,
    errorHandler: SdkErrorHandler = NoopSdkErrorHandler,
): OpenTelemetry {
    val factory = selectOtelSdkFactory(sdkFactories, useKotlinSdk)
    val contextStorage = selectContextStorage(factory, sdkFactories)
    return factory.create {
        clock(clock)
        contextStorage?.let { context { storage { it } } }
        errorHandler(errorHandler)
        tracerProvider { tracerProvider() }
        loggerProvider { loggerProvider() }
    }
}

/**
 * Shares implicit context with opentelemetry-java when it's bundled, so customer OTel Java code interoperates.
 * Otherwise uses the selected factory's default storage.
 */
internal fun selectContextStorage(factory: OtelSdkFactory, sdkFactories: List<OtelSdkFactory>): CurrentContextStorage? =
    (sdkFactories - factory).firstNotNullOfOrNull { it.createSharedContextStorage() }
        ?: factory.createDefaultContextStorage()

internal fun OpenTelemetry.getDefaultContext(): Context? {
    return currentContext().getEmbraceSpan()?.createContext()
}
