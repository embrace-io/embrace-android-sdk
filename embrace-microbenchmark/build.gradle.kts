import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    alias(libs.plugins.benchmark)
}

android {
    namespace = "io.embrace.android.embracesdk.benchmark"

    // Builds of this module that run on one shared emulator replace each other's test package, so a run that has to be
    // left alone gives its own with -PbenchmarkTestApplicationId=<package>.
    providers.gradleProperty("benchmarkTestApplicationId").orNull?.let { testApplicationId ->
        defaultConfig.testApplicationId = testApplicationId
    }
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.benchmark.junit4.AndroidBenchmarkRunner"
        testInstrumentationRunnerArguments["androidx.benchmark.suppressErrors"] = "EMULATOR,LOW-BATTERY"
    }

    testBuildType = "release"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildTypes {
        release {
            isDefault = true
            isMinifyEnabled = false
        }
    }
    testOptions.unitTests.isReturnDefaultValues = true
    lint {
        ignoreTestSources = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
        optIn.add("io.opentelemetry.kotlin.ExperimentalApi")
    }
}

// Linting the release variant runs lintAnalyzeRelease on every library it depends on, so keep lint
// out of `check` to keep local builds fast. CI runs it via the root `ciBuild` task.
tasks.named("check") {
    setDependsOn(dependsOn.filterNot { it is TaskProvider<*> && it.name == "lint" })
}

// The test fakes bring Robolectric with them, and with it on the device the benchmark rule's permission rule finds
// Robolectric's implementation of it, which fails on a real runtime. Nothing that runs on a device needs it.
configurations.matching { it.name.contains("AndroidTest", ignoreCase = true) }.configureEach {
    exclude(group = "org.robolectric")
}

dependencies {
    implementation(libs.opentelemetry.kotlin.api)
    implementation(libs.opentelemetry.kotlin.compat)
    implementation(platform(libs.okhttp.bom))
    implementation(libs.okhttp)
    implementation(project(":embrace-android-sdk"))
    implementation(project(":embrace-android-core"))
    implementation(project(":embrace-android-config"))
    implementation(project(":embrace-android-envelope"))
    implementation(project(":embrace-android-otel"))
    implementation(project(":embrace-android-infra"))
    implementation(project(":embrace-android-utils"))
    implementation(project(":embrace-android-payload"))
    implementation(project(":embrace-android-session-persistence"))
    implementation(project(":embrace-android-instrumentation-api"))

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.benchmark.junit4)
    androidTestImplementation(project(":embrace-android-otel-fakes"))

    testImplementation(libs.junit)
    testImplementation(project(":embrace-test-common"))
    testImplementation(project(":embrace-android-otel-fakes"))
}
