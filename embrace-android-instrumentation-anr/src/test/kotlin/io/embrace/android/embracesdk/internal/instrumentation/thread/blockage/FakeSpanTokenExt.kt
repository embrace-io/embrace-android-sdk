package io.embrace.android.embracesdk.internal.instrumentation.thread.blockage

import io.embrace.android.embracesdk.fakes.FakeSpanToken
import io.embrace.android.embracesdk.internal.clock.nanosToMillis
import io.embrace.android.embracesdk.semconv.EmbAnrAttributes

internal fun FakeSpanToken.intervalCode(): String? = attributes[EmbAnrAttributes.INTERVAL_CODE]

internal fun FakeSpanToken.lastKnownTimeMs(): Long? =
    attributes[EmbAnrAttributes.LAST_KNOWN_TIME_UNIX_NANO]?.toLong()?.nanosToMillis()

internal fun FakeSpanToken.sampleTimesMs(): List<Long> = events.map { it.timestampNanos.nanosToMillis() }
