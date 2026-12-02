package io.embrace.android.embracesdk.testcases.features.state.support

import io.embrace.android.embracesdk.assertions.findSessionPartSpan
import io.embrace.android.embracesdk.assertions.findSpansByName
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span

private const val APPLIED_LIMIT_PREFIX = "emb.private.applied_limit."

internal fun Envelope<SessionPartPayload>.changeLog(): Span = findSpansByName("emb-states").single()

internal fun Envelope<SessionPartPayload>.changeLogOrNull(): Span? = findSpansByName("emb-states").singleOrNull()

internal fun Envelope<SessionPartPayload>.limitCount(name: String): String? =
    findSessionPartSpan().attributeValue("$APPLIED_LIMIT_PREFIX$name.drop")
