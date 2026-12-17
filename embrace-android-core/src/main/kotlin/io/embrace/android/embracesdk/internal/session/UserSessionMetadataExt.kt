package io.embrace.android.embracesdk.internal.session

/**
 * This user session as it is persisted. An unclassified user session is persisted as background-only, so that a process death
 * inside the background-startup window reads as a background start.
 */
internal fun UserSessionMetadata.toPersisted(): UserSessionMetadata.Classified = when (this) {
    is UserSessionMetadata.Classified -> this
    is UserSessionMetadata.Unclassified -> classify(isBackgroundOnly = true)
}

/**
 * Whether this user session is persisted with a different background-only flag from [previous], or false if there is no
 * [previous].
 */
internal fun UserSessionMetadata.isReclassificationOf(previous: UserSessionMetadata?): Boolean =
    previous != null && previous.toPersisted().isBackgroundOnly != toPersisted().isBackgroundOnly
