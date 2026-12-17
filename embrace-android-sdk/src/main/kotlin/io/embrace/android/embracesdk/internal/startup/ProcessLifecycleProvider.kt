package io.embrace.android.embracesdk.internal.startup

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import io.embrace.android.embracesdk.internal.session.lifecycle.ActivityProcessLifecycleTracker

/**
 * Observes activities from before the first is created, so that the process state is right however late the SDK starts.
 */
internal open class ProcessLifecycleProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        (context?.applicationContext as? Application)?.let(ActivityProcessLifecycleTracker::attach)
        return true
    }

    override fun query(uri: Uri, columns: Array<String>?, where: String?, args: Array<String>?, order: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, where: String?, args: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<String>?): Int = 0
}
