package io.embrace.android.embracesdk.internal.session.lifecycle

import android.app.Activity
import android.content.Context
import android.os.Build
import android.view.View
import android.view.inspector.WindowInspector
import androidx.annotation.RequiresApi
import io.embrace.android.embracesdk.internal.arch.navigation.findActivity

/**
 * Finds the activities whose windows are showing. Before API 29 this only considers [startupContext], if it is an activity.
 * Misses an activity that is still being created, started or resumed. Must be called on the main thread.
 */
internal fun findShowingActivities(startupContext: Context): List<Activity> {
    val windowContexts = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        Api29Impl.getWindowContexts()
    } else {
        emptyList()
    }
    return (windowContexts + startupContext).mapNotNull { it.findActivity() }.distinct().filter { it.isShowing() }
}

private fun Activity.isShowing(): Boolean {
    val decorView = window?.peekDecorView() ?: return false
    return decorView.parent != null && decorView.visibility == View.VISIBLE
}

@RequiresApi(Build.VERSION_CODES.Q)
private object Api29Impl {
    // the decor view's own context doesn't lead to the activity, but the content view's does
    fun getWindowContexts(): List<Context> = WindowInspector.getGlobalWindowViews().mapNotNull { view ->
        view.findViewById<View>(android.R.id.content)?.context
    }
}
