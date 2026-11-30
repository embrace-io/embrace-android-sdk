package io.embrace.android.gradle.plugin.network

enum class EmbraceEndpoint(val url: String) {
    BuildData("/v2/debug/android/build"),
    SourceMap("/v2/store/sourcemap"),
    NdkHandshake("/v2/store/ndk/handshake"),
    Ndk("/v2/store/ndk"),
    Proguard("/v2/store/proguard"),
    MethodMap("/v2/store/methodmap"),
    LineMap("/v2/store/linemap"),
}
