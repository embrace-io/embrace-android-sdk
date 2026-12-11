plugins {
    id("embrace-prod-android-conventions")
}

description = "Embrace Android SDK: OpenTelemetry Kotlin SDK"

android {
    namespace = "io.embrace.android.embracesdk.otel.kotlin"
}

dependencies {
    compileOnly(project(":embrace-android-api"))
    implementation(project(":embrace-android-otel"))
    implementation(libs.opentelemetry.kotlin.api)
    implementation(libs.opentelemetry.kotlin.sdk.api)
    implementation(libs.opentelemetry.kotlin.sdk)
    implementation(libs.opentelemetry.kotlin.context.threadlocal)
}
