import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    alias(libs.plugins.benchmark)
}

android {
    namespace = "io.embrace.android.embracesdk.benchmark"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.benchmark.junit4.AndroidBenchmarkRunner"
        testInstrumentationRunnerArguments["androidx.benchmark.suppressErrors"] = "EMULATOR,LOW-BATTERY"

        // lets a run install its test package under an id of its own, so that another checkout's run on the same device
        // cannot replace it part way through
        providers.gradleProperty("embrace.benchmarkTestApplicationId").orNull?.let { testApplicationId = it }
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

// Robolectric arrives with the shared test fakes and registers a thread checker meant for the JVM, which breaks the test
// runner on a device, so it is kept off the instrumented test classpath
configurations.matching { it.name.contains("AndroidTest") }.configureEach {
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
