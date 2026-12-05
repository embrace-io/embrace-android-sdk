package io.embrace.android.embracesdk.testcases.features.state

import io.embrace.android.embracesdk.internal.arch.schema.SchemaType.State

internal class TestV2State(initialValue: String) : State<String>(initialValue, TestV2StateDataSource.NAME)
