plugins {
    id("embrace-prod-android-conventions")
}

description = "Embrace Android SDK: OTel"

android {
    namespace = "io.embrace.android.embracesdk.otel"
}

dependencies {
    implementation(project(":embrace-android-infra"))
    implementation(project(":embrace-android-limits"))
    implementation(project(":embrace-android-utils"))
    implementation(project(":embrace-android-payload"))
    implementation(project(":embrace-android-instrumentation-schema"))
    implementation(project(":embrace-android-semconv"))
    compileOnly(project(":embrace-android-api"))
    testImplementation(project(":embrace-android-payload"))
    testImplementation(project(":embrace-android-api"))

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.opentelemetry.kotlin.api)
    implementation(libs.opentelemetry.kotlin.api.ext)
    implementation(libs.opentelemetry.kotlin.sdk.api)
    implementation(libs.opentelemetry.kotlin.exporters.core)
    implementation(libs.opentelemetry.kotlin.semconv)

    testImplementation(project(":embrace-android-otel-kotlin"))
    testImplementation(project(":embrace-android-otel-java"))
    testImplementation(libs.opentelemetry.kotlin.sdk)
    testImplementation(libs.opentelemetry.kotlin.compat)
    testImplementation(libs.opentelemetry.java.aliases)
    testImplementation(platform(libs.opentelemetry.bom))
    testImplementation(project(":embrace-test-common"))
    testImplementation(project(":embrace-android-otel-fakes"))
    testImplementation(libs.opentelemetry.api)
    testImplementation(libs.opentelemetry.sdk)
}
