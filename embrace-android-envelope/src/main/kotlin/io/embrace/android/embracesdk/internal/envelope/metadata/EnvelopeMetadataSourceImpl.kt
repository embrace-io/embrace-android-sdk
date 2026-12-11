package io.embrace.android.embracesdk.internal.envelope.metadata

import io.embrace.android.embracesdk.internal.payload.EnvelopeMetadata
import java.util.Locale
import java.util.TimeZone

class EnvelopeMetadataSourceImpl(
    private val userIdProvider: () -> String?,
) : EnvelopeMetadataSource {

    override fun getEnvelopeMetadata(): EnvelopeMetadata = EnvelopeMetadata(
        userId = userIdProvider(),
        timezoneDescription = TimeZone.getDefault().id,
        locale = Locale.getDefault().language + "_" + Locale.getDefault().country,
    )
}
