package io.embrace.android.embracesdk.internal.state

/**
 * Declares a state once from its owning data source. Reference identity distinguishes the accepted
 * declaration from any subsequent declaration for the same name.
 */
class StateDeclaration(
    val name: String,
    val maxChangesPerPart: Int,
    val attributeKeys: List<String> = emptyList(),
    val hostedReportReceiver: HostedStateReportReceiver? = null,
)
