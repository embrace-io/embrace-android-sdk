package io.embrace.android.embracesdk.internal.otel.kotlin

import io.embrace.android.embracesdk.internal.otel.sdk.OtelSdkFactory
import io.opentelemetry.kotlin.OpenTelemetry
import io.opentelemetry.kotlin.context.CurrentContextStorage
import io.opentelemetry.kotlin.context.createThreadLocalCurrentContextStorage
import io.opentelemetry.kotlin.createOpenTelemetry
import io.opentelemetry.kotlin.init.OpenTelemetryConfigDsl

internal class KotlinOtelSdkFactory : OtelSdkFactory {

    override val isKotlinSdk: Boolean = true

    override fun create(config: OpenTelemetryConfigDsl.() -> Unit): OpenTelemetry = createOpenTelemetry(config)

    override fun createDefaultContextStorage(): CurrentContextStorage = createThreadLocalCurrentContextStorage()
}
