plugins {
    id("embrace-public-api-conventions")
}

description = "Embrace Android SDK: OpenTelemetry Java API"

android {
    namespace = "io.embrace.android.embracesdk.otel.java"
    defaultConfig.consumerProguardFiles("embrace-proguard.cfg")
}

dependencies {
    compileOnly(project(":embrace-android-api"))
    compileOnly(platform(libs.opentelemetry.bom))
    compileOnly(libs.opentelemetry.sdk)

    implementation(project(":embrace-android-otel"))
    implementation(libs.opentelemetry.kotlin.api)
    implementation(libs.opentelemetry.kotlin.sdk.api)
    implementation(libs.opentelemetry.java.aliases)
    implementation(libs.opentelemetry.kotlin.compat)

    testImplementation(project(":embrace-android-api"))
    testImplementation(platform(libs.opentelemetry.bom))
    testImplementation(libs.opentelemetry.api)
}
