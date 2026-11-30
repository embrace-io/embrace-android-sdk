import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.embrace)
    alias(libs.plugins.metro)
}

embrace {
    bytecodeInstrumentation {
        firebasePushNotificationsEnabled.set(true)
    }
}

android {
    namespace = "io.embrace.android.exampleapp"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "io.embrace.android.exampleapp"
        minSdk = 24
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    testBuildType = providers.gradleProperty("testBuildType").getOrElse("debug")

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
        }
        // The benchmark build types' embrace-config.json give the app a placeholder app_id, since the SDK takes a
        // different startup path without one, and point its config and data endpoints at the endpoint the benchmark
        // serves on the device (LocalEmbraceEndpoint, in the repo's embrace-benchmark-endpoint), so a benchmark launch
        // sends nothing off the device. The app_id in those files wins over EMBRACE_APP_ID. Build them with
        // -Pembrace.disableMappingFileUpload=true when EMBRACE_API_TOKEN is set, or the plugin uploads the mapping
        // file and native symbols for the placeholder app.
        create("benchmark") {
            initWith(buildTypes.getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            isDebuggable = false
        }
        create("benchmarkOtelRegular") {
            initWith(buildTypes.getByName("benchmark"))
        }
        create("obfuscated") {
            initWith(buildTypes.getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
        create("otelRegular") {
            initWith(buildTypes.getByName("debug"))
            matchingFallbacks += listOf("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        compose = true
    }
    externalNativeBuild {
        cmake {
            path("src/main/cpp/CMakeLists.txt")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

// The benchmark build types trust the root of the certificates the benchmarks' fake backend serves HTTPS with, for
// localhost alone (src/benchmark/res/xml/network_security_config.xml). The repo's embrace-test-api-server generates
// them for each build and offers them as fakeBackendTlsElements; this puts the root in those build types' resources.
val benchmarkBuildTypes = setOf("benchmark", "benchmarkOtelRegular")
val fakeBackendTls = configurations.dependencyScope("fakeBackendTls")
val fakeBackendTlsFiles = configurations.resolvable("fakeBackendTlsFiles") {
    extendsFrom(fakeBackendTls.get())
    attributes { attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, "fake-backend-tls")) }
}
val fakeBackendRootRes = tasks.register<FakeBackendRootRes>("fakeBackendRootRes") {
    tls.from(fakeBackendTlsFiles)
    res.set(layout.buildDirectory.dir("generated/fakeBackendRootRes"))
}
androidComponents {
    onVariants(selector().all()) { variant ->
        if (variant.buildType in benchmarkBuildTypes) {
            variant.sources.res?.addGeneratedSourceDirectory(fakeBackendRootRes, FakeBackendRootRes::res)
        }
        // it shares the benchmark build type's network security config
        if (variant.buildType == "benchmarkOtelRegular") {
            variant.sources.res?.addStaticSourceDirectory("src/benchmark/res")
        }
    }
}

/** Copies the fake backend's root certificate in as the raw resource `fake_backend_root`. */
abstract class FakeBackendRootRes : DefaultTask() {
    @get:InputFiles
    abstract val tls: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val res: DirectoryProperty

    @TaskAction
    fun copy() {
        val raw = res.get().dir("raw").asFile
        raw.deleteRecursively()
        raw.mkdirs()
        tls.asFileTree.matching { include("fake-backend-root.pem") }.singleFile
            .copyTo(raw.resolve("fake_backend_root.pem"))
    }
}

dependencies {
    "fakeBackendTls"(project(":embrace-test-api-server"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.navigation.fragment)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.kotlinx.serialization.core)
    implementation(libs.kotlinx.serialization.json)
    add("kotlinCompilerPluginClasspath", libs.kotlin.serialization.compiler.plugin)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material)
    implementation(libs.androidx.material.icons)
    implementation(libs.okhttp)
    implementation(libs.coil.compose)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.ui)
    implementation(platform(libs.opentelemetry.bom))
    implementation(libs.opentelemetry.api)
    implementation(libs.opentelemetry.sdk)
    implementation(libs.firebase.messaging)
    implementation(libs.embrace.android.otel.java)
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")

    // uncomment to enable debugging through source contained in those modules

//    implementation(libs.embrace.android.api)
//    implementation(libs.embrace.android.core)
//    implementation(libs.embrace.android.otel)
//    implementation(libs.embrace.android.payload)
//    implementation(libs.embrace.android.delivery)
//    implementation(libs.embrace.android.telemetry.persistence)
//    implementation(libs.embrace.android.instrumentation.api)
//    implementation(libs.embrace.android.okhttp)
//    implementation(libs.embrace.android.network.common)
//    implementation(libs.embrace.android.sdk)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
