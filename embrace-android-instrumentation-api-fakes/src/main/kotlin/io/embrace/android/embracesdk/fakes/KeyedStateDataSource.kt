package io.embrace.android.embracesdk.fakes

import io.embrace.android.embracesdk.internal.arch.InstrumentationArgs
import io.embrace.android.embracesdk.internal.arch.datasource.StateDataSource
import io.embrace.android.embracesdk.internal.arch.datasource.StateInstrumentationProvider
import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.State

/**
 * State data source whose changes may carry attributes, and whose limit on changes is far above what any real state declares, so
 * that a test can fill a session part with more changes than its states' own limits would let through.
 *
 * It only exists where the newer state model is on, so it changes nothing for tests of the older one.
 */
class KeyedStateDataSource(
    args: InstrumentationArgs,
) : StateDataSource<Any>(
    args = args,
    stateTypeFactory = ::KeyedState,
    defaultValue = "UNKNOWN",
    maxTransitions = MAX_CHANGES,
    changeAttributeKeys = DECLARED_KEYS,
) {
    override val takesHostedReports: Boolean = true

    override fun hostedValue(text: String): Any? = text.takeUnless { it == UNUSABLE_HOSTED_TEXT }

    companion object {
        const val STATE_NAME: String = "test-keyed"
        const val MAX_CHANGES: Int = 20_000

        /**
         * The one text a hosted report may carry that this state cannot make a value of.
         */
        const val UNUSABLE_HOSTED_TEXT: String = "unusable"

        /**
         * A key far longer than a key may be, and a second one that is the same up to well past that length.
         */
        val OVERLONG_KEY: String = "long-".repeat(300) + "first"
        val OVERLONG_KEY_TWIN: String = "long-".repeat(300) + "second"

        /**
         * More keys than a state may keep, with two the SDK reserves, one repeated and two over-long ones among them.
         */
        val DECLARED_KEYS: List<String> =
            listOf("emb.app.state.new_value", "emb.state.custom", OVERLONG_KEY, OVERLONG_KEY_TWIN, "k1", "k1") +
                (2..9).map { "k$it" }
    }
}

class KeyedState(initialValue: Any) : State<Any>(initialValue, KeyedStateDataSource.STATE_NAME)

class KeyedStateInstrumentationProvider : StateInstrumentationProvider<KeyedStateDataSource, Any>(
    configGate = { configService.stateV2Enabled },
) {
    override fun factoryProvider(args: InstrumentationArgs): () -> KeyedStateDataSource = { KeyedStateDataSource(args) }
}
