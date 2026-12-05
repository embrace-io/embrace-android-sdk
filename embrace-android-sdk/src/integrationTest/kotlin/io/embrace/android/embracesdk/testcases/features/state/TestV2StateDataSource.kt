package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource

/**
 * Test-only v2 state. Its per-state limit exceeds the global one so tests can hit the global cap, it declares two change attributes,
 * and it accepts hosted SDK reports with one rejected text, none of which the built-in states do.
 */
internal class TestV2StateDataSource(args: InstrumentationArgs) : StateDataSource<String>(
    args = args,
    stateTypeFactory = ::TestV2State,
    defaultValue = FIRST_VALUE,
    maxTransitions = CHANGE_LIMIT,
) {
    override val stateAttributeKeys: List<String> = listOf(REASON_KEY, RECORD_ID_KEY)

    override val takesHostedReports: Boolean = true

    override fun hostedValue(text: String): String? = text.takeUnless { it == REFUSED_TEXT }

    companion object {
        const val NAME: String = "test-v2"
        const val FIRST_VALUE: String = "unknown"
        const val CHANGE_LIMIT: Int = 20_000
        const val REASON_KEY: String = "test.reason"

        /** The key of the record id the SDK gives every log, which a state may also declare. */
        const val RECORD_ID_KEY: String = "log.record.uid"
        const val REFUSED_TEXT: String = "refused"
    }
}
