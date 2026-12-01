package io.embrace.android.embracesdk.internal.instrumentation.startup.activity

/**
 * The defined stages in the UI Load lifecycle for which child spans will be logged, if applicable.
 */
enum class LifecycleStage(private val typeName: String) {
    Create("create"),
    Start("start"),
    Resume("resume"),
    Render("render"),
    Ready("ready"),
    ;

    fun spanName(componentName: String): String = "$componentName-$typeName"
}
