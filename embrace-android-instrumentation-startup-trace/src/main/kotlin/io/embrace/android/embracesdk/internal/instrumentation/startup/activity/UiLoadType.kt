package io.embrace.android.embracesdk.internal.instrumentation.startup.activity

/**
 * The type of UI load being traced
 */
internal enum class UiLoadType(val typeName: String) {
    /**
     * Load where the Activity instance has to be created
     */
    Cold("cold"),

    /**
     * Load where the instance has already been created and just needs to be started and resumed (e.g. foregrounding)
     */
    Hot("hot"),
}
