package io.embrace.android.embracesdk.internal.arch.datasource

/**
 * What a [StateReporter] asks of the data source whose state it reports.
 */
interface ReportedState<T : Any> {

    fun textOf(value: T): String

    /**
     * Whether the SDK made [value] up where an app could have given the same text.
     */
    fun isGenerated(value: T): Boolean

    /**
     * What is known of [value] as the state moves away from it. Gathering can reset what was gathered, so this is
     * called a single time per change and never for a repeat.
     */
    fun attributesOfValueBeingLeft(value: T): Map<String, String>

    /**
     * The value a hosted SDK's [text] stands for, or null if it cannot be turned into one.
     */
    fun hostedValueOf(text: String): T?
}
