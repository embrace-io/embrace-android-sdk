package io.embrace.android.embracesdk.benchmark.state

import io.embrace.android.embracesdk.internal.arch.schema.SchemaType

/**
 * A state as the SDK recorded one before state changes were journaled, using one dedicated span per session part.
 */
internal class BenchmarkState(initialValue: String, name: String) : SchemaType.State<String>(initialValue, name)
