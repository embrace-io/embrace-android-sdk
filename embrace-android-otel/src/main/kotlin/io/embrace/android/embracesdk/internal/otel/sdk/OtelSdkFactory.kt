package io.embrace.android.embracesdk.internal.otel.sdk

import io.embrace.android.embracesdk.internal.logging.ErrorHandler
import io.embrace.android.embracesdk.internal.logging.SdkErrorType
import io.embrace.android.embracesdk.internal.logging.guardSdkCode
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.CurrentContextStorage
import io.opentelemetry.kotlin.init.OpenTelemetryConfigDsl
import java.util.ServiceLoader

/**
 * Constructs an opentelemetry-kotlin SDK.
 */
interface OtelSdkFactory {

    /**
     * True for the pure Kotlin implementation, false for the opentelemetry-java backed 'compat' one.
     */
    val isKotlinSdk: Boolean

    /**
     * Creates an SDK instance given the config.
     */
    fun create(config: OpenTelemetryConfigDsl.() -> Unit): OpenTelemetry

    /**
     * Context storage that another implementation should use so that both share the current context.
     */
    fun createSharedContextStorage(): CurrentContextStorage? = null

    /**
     * Context storage to use when no other implementation shares one. Null keeps the implementation's own default.
     */
    fun createDefaultContextStorage(): CurrentContextStorage? = null
}

/**
 * Loads the [OtelSdkFactory] implementations declared via SPI, skipping any that fail to load. Keep the
 * load(...).iterator() shape: R8's ServiceLoaderRewriter only removes the lookup for that pattern.
 */
fun loadOtelSdkFactories(errorHandler: ErrorHandler): List<OtelSdkFactory> {
    val factories = mutableListOf<OtelSdkFactory>()
    val iterator = ServiceLoader.load(OtelSdkFactory::class.java, OtelSdkFactory::class.java.classLoader).iterator()

    while (errorHandler.guardSdkCode(SdkErrorType.OtelSdkLoadFail, false, iterator::hasNext)) {
        errorHandler.guardSdkCode(SdkErrorType.OtelSdkLoadFail) { factories.add(iterator.next()) }
    }
    return factories
}

/**
 * Picks the implementation matching [preferKotlinSdk], falling back to whichever one is available.
 */
fun selectOtelSdkFactory(factories: List<OtelSdkFactory>, preferKotlinSdk: Boolean): OtelSdkFactory {
    val factory = factories.firstOrNull { it.isKotlinSdk == preferKotlinSdk } ?: factories.firstOrNull()
    return checkNotNull(factory) {
        "No OpenTelemetry SDK found. Add embrace-android-otel-kotlin or embrace-android-otel-java as a dependency."
    }
}
