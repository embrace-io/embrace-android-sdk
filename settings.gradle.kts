include(
    ":embrace-android-api",
    ":embrace-internal-api",
    ":embrace-android-sdk",
    ":embrace-android-core",
    ":embrace-android-config",
    ":embrace-android-config-fakes",
    ":embrace-android-envelope",
    ":embrace-android-error-handling",
    ":embrace-android-infra",
    ":embrace-android-storage",
    ":embrace-android-limits",
    ":embrace-android-state",
    ":embrace-android-utils",
    ":embrace-android-instrumentation-vitals",
    ":embrace-android-instrumentation-api",
    ":embrace-android-instrumentation-api-fakes",
    ":embrace-android-instrumentation-schema",
    ":embrace-android-semconv",
    ":embrace-android-instrumentation-anr",
    ":embrace-android-instrumentation-app-exit-info",
    ":embrace-android-instrumentation-androidx-navigation",
    ":embrace-android-instrumentation-compose-tap",
    ":embrace-android-instrumentation-crash-jvm",
    ":embrace-android-instrumentation-crash-ndk",
    ":embrace-android-instrumentation-fcm",
    ":embrace-android-instrumentation-huc",
    ":embrace-android-instrumentation-huc-lite",
    ":embrace-android-instrumentation-leaks",
    ":embrace-android-instrumentation-network-common",
    ":embrace-android-instrumentation-navigation",
    ":embrace-android-instrumentation-network-status",
    ":embrace-android-instrumentation-okhttp",
    ":embrace-android-instrumentation-power-save",
    ":embrace-android-instrumentation-profiler",
    ":embrace-android-instrumentation-startup-trace",
    ":embrace-android-instrumentation-taps",
    ":embrace-android-instrumentation-thermal-state",
    ":embrace-android-instrumentation-view",
    ":embrace-android-instrumentation-webview",
    ":embrace-android-payload",
    ":embrace-android-telemetry-persistence",
    ":embrace-android-session-persistence",
    ":embrace-android-delivery",
    ":embrace-android-delivery-fakes",
    ":embrace-android-otel",
    ":embrace-android-otel-fakes",
    ":embrace-android-otel-java",
    ":embrace-lint",
    ":embrace-perfetto-analysis",
    ":embrace-test-common",
    ":embrace-test-fakes",
    ":embrace-test-api-server",
    ":embrace-benchmark-common",
    ":embrace-benchmark-endpoint",
    ":embrace-gradle-plugin",
    ":embrace-bytecode-instrumentation-tests",
    ":embrace-gradle-plugin-integration-tests",
    ":embrace-microbenchmark",
    ":embrace-macrobenchmark",
    ":embrace-macrobenchmark-app",
    ":embrace-minified-test-app",
    ":embrace-apk-size",
    ":embrace-analysis-cli",
)

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        mavenLocal {
            content {
                includeGroup("io.opentelemetry.kotlin")
            }
        }
    }
}
