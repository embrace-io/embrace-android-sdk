package io.embrace.android.embracesdk.internal.envelope.metadata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

internal class EnvelopeMetadataSourceImplTest {

    @Test
    fun getEnvelopeMetadata() {
        val metadata = EnvelopeMetadataSourceImpl { "userId" }.getEnvelopeMetadata()
        assertEquals("userId", metadata.userId)
        assertNotNull(metadata.timezoneDescription)
        assertNotNull(metadata.locale)
    }
}
