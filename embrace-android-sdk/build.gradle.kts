plugins {
    id("embrace-public-api-conventions")
    id("embrace-test-kotlin-compiler-conventions")
    id("com.google.devtools.ksp")
}

description = "Embrace Android SDK: Core"

android {
    defaultConfig {
        namespace = "io.embrace.android.embracesdk"
        consumerProguardFiles("embrace-proguard.cfg")
    }
    testOptions.unitTests.isIncludeAndroidResources = true
}

kotlin {
    compilerOptions {
        optIn.add("io.embrace.android.embracesdk.annotation.InternalApi")
    }
}

dependencies {
    api(project(":embrace-android-api"))
    implementation(project(":embrace-android-infra"))
    implementation(project(":embrace-android-storage"))
    implementation(project(":embrace-android-utils"))
    implementation(project(":embrace-android-core"))
    implementation(project(":embrace-android-payload"))
    implementation(project(":embrace-android-config"))
    implementation(project(":embrace-android-delivery"))
    implementation(project(":embrace-android-envelope"))
    implementation(project(":embrace-internal-api"))
    implementation(project(":embrace-android-otel"))
    implementation(project(":embrace-android-otel-kotlin"))
    implementation(project(":embrace-android-otel-java"))
    implementation(project(":embrace-android-instrumentation-schema"))
    implementation(project(":embrace-android-instrumentation-api"))
    implementation(project(":embrace-android-instrumentation-network-common"))

    // automatically included instrumentation
    implementation(project(":embrace-android-instrumentation-anr"))
    implementation(project(":embrace-android-instrumentation-app-exit-info"))
    implementation(project(":embrace-android-instrumentation-crash-jvm"))
    implementation(project(":embrace-android-instrumentation-crash-ndk"))
    implementation(project(":embrace-android-instrumentation-fcm"))
    implementation(project(":embrace-android-instrumentation-huc-lite"))
    implementation(project(":embrace-android-instrumentation-leaks"))
    implementation(project(":embrace-android-instrumentation-navigation"))
    implementation(project(":embrace-android-instrumentation-network-status"))
    implementation(project(":embrace-android-instrumentation-okhttp"))
    implementation(project(":embrace-android-instrumentation-power-save"))
    implementation(project(":embrace-android-instrumentation-startup-trace"))
    implementation(project(":embrace-android-instrumentation-taps"))
    implementation(project(":embrace-android-instrumentation-thermal-state"))
    implementation(project(":embrace-android-instrumentation-view"))
    implementation(project(":embrace-android-instrumentation-vitals"))
    implementation(project(":embrace-android-instrumentation-webview"))

    // lifecycle
    implementation(libs.lifecycle.runtime)
    implementation(libs.lifecycle.process)
    testImplementation(libs.lifecycle.testing)

    implementation(libs.androidx.startup)
    implementation(libs.profileinstaller)

    implementation(libs.opentelemetry.kotlin.api)
    implementation(libs.opentelemetry.kotlin.api.ext)
    implementation(libs.opentelemetry.kotlin.sdk.api)
    implementation(libs.opentelemetry.kotlin.semconv)
    implementation(libs.opentelemetry.kotlin.noop)
    implementation(platform(libs.okhttp.bom))
    implementation(libs.okhttp)

    testImplementation(libs.opentelemetry.java.aliases)
    testImplementation(project(":embrace-test-fakes"))
    testImplementation(project(":embrace-android-session-persistence"))
    testImplementation(project(":embrace-android-config-fakes"))
    testImplementation(project(":embrace-android-delivery-fakes"))
    testImplementation(project(":embrace-android-instrumentation-api-fakes"))
    testImplementation(project(":embrace-android-otel-fakes"))
    testImplementation(project(":embrace-android-instrumentation-androidx-navigation"))
    testImplementation(project(":embrace-test-api-server"))
    testImplementation(platform(libs.okhttp.bom))
    testImplementation(libs.mockwebserver)
    testImplementation(platform(libs.opentelemetry.bom))
    testImplementation(libs.opentelemetry.sdk)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.navigation.fragment)
    testImplementation(libs.androidx.navigation.compose)
    testImplementation(libs.androidx.navigation.testing)
    testImplementation(libs.androidx.navigation3.runtime)
    testImplementation(libs.androidx.navigation3.ui)
    testImplementation(libs.opentelemetry.kotlin.compat)
    testImplementation(libs.kotlinx.serialization.core)

    // instrumented tests. StrictMode can only observe real disk I/O on a device, so these tests
    // cannot be written against Robolectric. See StrictModeStartupTest for detail.
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.annotation)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
    // the module's project deps are 'implementation', so anything androidTest needs to name
    // directly has to be declared again here.
    androidTestImplementation(project(":embrace-android-core"))
    androidTestImplementation(project(":embrace-android-config-fakes"))
    androidTestImplementation(project(":embrace-android-otel-fakes"))
    androidTestImplementation(project(":embrace-test-common"))
    // required because embrace-android-conventions sets execution = ANDROIDX_TEST_ORCHESTRATOR
    androidTestUtil(libs.androidx.test.orchestrator)
}
