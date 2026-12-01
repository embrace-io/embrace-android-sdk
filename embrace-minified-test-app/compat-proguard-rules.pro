# Stands in for the Embrace gradle plugin setting sdk_config.otel.enable_otel_kotlin_sdk, which
# this app doesn't apply. Targets the interface because callers invoke it through
# EnabledFeatureConfig, which R8 can't always resolve to EnabledFeatureConfigImpl.
-assumevalues interface io.embrace.android.embracesdk.internal.config.instrumented.schema.EnabledFeatureConfig {
    boolean isOtelKotlinSdkEnabled() return false;
}
