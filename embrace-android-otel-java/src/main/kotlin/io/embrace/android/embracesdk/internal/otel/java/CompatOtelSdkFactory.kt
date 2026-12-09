package io.embrace.android.embracesdk.internal.otel.java

import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkFactory
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.CurrentContextStorage
import io.opentelemetry.kotlin.context.createOtelJavaCurrentContextStorage
import io.opentelemetry.kotlin.createCompatOpenTelemetry
import io.opentelemetry.kotlin.init.OpenTelemetryConfigDsl

/**
 * Creates opentelemetry-kotlin's 'compat' implementation, which wraps opentelemetry-java.
 */
internal class CompatOtelSdkFactory : OtelSdkFactory {

    init {
        // use opentelemetry-java's default ThreadLocal ContextStorage, bypassing an SPI lookup that violates strict mode.
        // Runs whenever this module is loaded, even if the Kotlin SDK is selected: the shared context storage,
        // getJavaOpenTelemetry() and customer OTel Java code all still reach the Java context API.
        System.setProperty("io.opentelemetry.context.contextStorageProvider", "default")
    }

    override val isKotlinSdk: Boolean = false

    override fun create(config: OpenTelemetryConfigDsl.() -> Unit): OpenTelemetry = createCompatOpenTelemetry(config)

    override fun createSharedContextStorage(): CurrentContextStorage = createOtelJavaCurrentContextStorage()
}
