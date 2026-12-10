plugins {
    id("embrace-prod-android-conventions")
}

description = "Embrace Android SDK: NDK Crash Instrumentation"

android {
    namespace = "io.embrace.android.embracesdk.instrumentation.crash.ndk"
    ndkVersion = "29.0.14206865"

    externalNativeBuild {
        cmake {
            path = file("CMakeLists.txt")
        }
    }
    packaging {
        jniLibs.pickFirsts.add("**/*.so")
    }
    defaultConfig.consumerProguardFiles("embrace-proguard.cfg")
    providers.gradleProperty("embrace.abiFilters").orNull?.let {
        //noinspection ChromeOsAbiSupport only set on CI to match the emulator ABI
        defaultConfig.ndk.abiFilters += it.split(",")
    }
    // The native test library is only built for Debug (see CMakeLists.txt), so device tests run on debug.
    testBuildType = "debug"
    // Other modules only build release.
    buildTypes.getByName("debug").matchingFallbacks += "release"
}

androidComponents.beforeVariants(androidComponents.selector().withBuildType("debug")) { variant ->
    variant.enable = true
}

dependencies {
    implementation(project(":embrace-android-instrumentation-api"))
    implementation(project(":embrace-android-telemetry-persistence"))
    implementation(libs.opentelemetry.kotlin.api)

    testImplementation(project(":embrace-android-instrumentation-api-fakes"))
    testImplementation(project(":embrace-test-fakes")) // TODO: remove this dependency after full modularisation

    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestUtil(libs.androidx.test.orchestrator)
}
