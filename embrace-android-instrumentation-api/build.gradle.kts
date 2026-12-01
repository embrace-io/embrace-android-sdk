plugins {
    id("embrace-prod-android-conventions")
}

description = "Embrace Android SDK: Instrumentation API"

android {
    namespace = "io.embrace.android.embracesdk.internal.instrumentation"
    defaultConfig.consumerProguardFiles("embrace-proguard.cfg")
}

dependencies {
    api(project(":embrace-android-api"))
    api(project(":embrace-android-instrumentation-schema"))
    api(project(":embrace-android-infra"))
    api(project(":embrace-android-storage"))
    api(project(":embrace-android-utils"))
    api(project(":embrace-android-config"))
    api(project(":embrace-android-payload"))
    api(project(":embrace-android-semconv"))
    api(project(":embrace-android-state"))
    api(libs.opentelemetry.kotlin.semconv)
    api(libs.androidx.annotation)

    testImplementation(project(":embrace-android-instrumentation-api-fakes"))
}
