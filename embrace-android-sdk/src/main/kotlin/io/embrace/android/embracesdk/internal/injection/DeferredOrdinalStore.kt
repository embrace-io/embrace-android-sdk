package io.embrace.android.embracesdk.internal.injection

import io.embrace.android.embracesdk.internal.store.Ordinal
import io.embrace.android.embracesdk.internal.store.OrdinalStore

/**
 * Resolves [delegate] on the first increment, so holding the store doesn't wait for it to open.
 */
internal class DeferredOrdinalStore(private val delegate: Lazy<OrdinalStore>) : OrdinalStore {
    override fun incrementAndGet(ordinal: Ordinal, scope: String?, seed: () -> Int): Int =
        delegate.value.incrementAndGet(ordinal, scope, seed)
}
