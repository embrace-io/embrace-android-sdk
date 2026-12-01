package io.embrace.android.embracesdk.internal.state

internal fun StateSnapshot.toMap(): Map<String, StateValue> = (0 until size).associate { nameAt(it) to valueAt(it) }
