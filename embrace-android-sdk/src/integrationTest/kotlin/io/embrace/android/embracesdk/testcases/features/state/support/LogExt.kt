package io.embrace.android.embracesdk.testcases.features.state.support

import io.embrace.android.embracesdk.internal.payload.Log

internal fun Log.attributeValue(key: String): String? = attributes?.singleOrNull { it.key == key }?.data

internal fun Log.stateValues(): Map<String, String> =
    PackedStateStamp(checkNotNull(attributeValue("emb.app.state.packed"))).parse().mapValues { it.value.first }

internal fun Log.stateSequence(): Long = checkNotNull(attributeValue("emb.app.state.seq")).toLong()
