package io.embrace.android.embracesdk.internal.instrumentation.fcm

class PushNotificationBreadcrumb {

    enum class NotificationType(val type: String) {
        Notification("notif"),
        Data("data"),

        // this is a notification + data
        NotificationAndData("notif-data"),
        Unknown("unknown"),
        ;

        companion object Builder {
            fun notificationTypeFor(hasData: Boolean, hasNotification: Boolean): NotificationType {
                return when {
                    hasData && hasNotification -> NotificationAndData
                    hasData && !hasNotification -> Data
                    !hasData && hasNotification -> Notification
                    else -> Unknown
                }
            }
        }
    }
}
