package io.embrace.android.embracesdk.internal.session.persistence.journal

import io.embrace.android.embracesdk.internal.session.persistence.StateJournalEntry
import io.embrace.android.embracesdk.internal.session.persistence.StateJournalFile

internal fun StateJournalEntry.toFrame(): ByteArray = StateJournalFile.ADAPTER.encode(StateJournalFile(entries = listOf(this)))
