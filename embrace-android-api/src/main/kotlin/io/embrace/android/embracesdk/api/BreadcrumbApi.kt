package io.embrace.android.embracesdk.api

import io.embrace.android.embracesdk.annotation.InternalApi

/**
 * Records breadcrumbs.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface BreadcrumbApi {

    /**
     * Adds a breadcrumb.
     *
     * Breadcrumbs track a user's journey through the application and will be shown on the timeline.
     *
     * @param message the name of the breadcrumb to add
     */
    public fun addBreadcrumb(message: String)
}
