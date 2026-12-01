package io.embrace.android.embracesdk.internal.state

/**
 * Registration of one state with [StateRecorder]. Updates are matched to it by reference, so a data source must reuse the
 * instance it registered.
 *
 * @param name the state's name
 * @param changeLimit how many changes of the state one session part may list
 * @param attributeKeys the keys a change of the state may carry attributes under
 * @param hostedReports where a value reported by a hosted layer is sent, or null if the state takes none
 */
class StateDeclaration(
    val name: String,
    val changeLimit: Int,
    val attributeKeys: List<String> = emptyList(),
    val hostedReports: HostedStateReportHandler? = null,
) {

    companion object {

        /**
         * Longest key a change attribute may have.
         */
        const val MAX_ATTRIBUTE_KEY_LENGTH: Int = 1000

        /**
         * Most attribute keys a state can declare for its changes.
         */
        const val MAX_ATTRIBUTE_KEYS: Int = 7
    }
}
