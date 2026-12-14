package io.embrace.android.embracesdk.internal.session.lifecycle

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo

/**
 * Reads this process's importance, or null if it can't be read. Makes a binder call, so keep it off the main thread.
 */
fun readProcessImportance(): Int? = runCatching {
    RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance
}.getOrNull()

/**
 * Whether [importance] means some of the app's UI is visible. A foreground service shows no UI, so doesn't count.
 */
internal fun isUiVisible(importance: Int?): Boolean =
    importance == RunningAppProcessInfo.IMPORTANCE_FOREGROUND || importance == RunningAppProcessInfo.IMPORTANCE_VISIBLE
