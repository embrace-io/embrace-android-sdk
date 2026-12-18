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
 * Whether the next launch would restore something other than [previous] from this user session, if both were persisted: another
 * user session or none, another background-only flag, or another part index. A change of last activity alone doesn't count.
 */
internal fun UserSessionMetadata?.isRestoredDifferentlyFrom(previous: UserSessionMetadata?): Boolean {
    val persisted = this?.toPersisted()
    val persistedBefore = previous?.toPersisted()
    return persisted?.userSessionId != persistedBefore?.userSessionId ||
        persisted?.isBackgroundOnly != persistedBefore?.isBackgroundOnly ||
        persisted?.partIndex != persistedBefore?.partIndex
}
