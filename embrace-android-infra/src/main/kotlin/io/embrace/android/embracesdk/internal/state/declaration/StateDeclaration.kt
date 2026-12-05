package io.embrace.android.embracesdk.internal.state.declaration

/**
 * Registration of a state with the recorder: [name], the per-part [changeLimit], the [attributeKeys] allowed on a change, and an
 * optional [hostedReceiver] for hosted SDK reports.
 *
 * Identity matters: the recorder only accepts updates holding the same instance it registered, so only the declaring data source can
 * post them.
 */
class StateDeclaration(
    val name: String,
    val changeLimit: Int,
    val attributeKeys: List<String>,
    val hostedReceiver: HostedStateReceiver?,
)
