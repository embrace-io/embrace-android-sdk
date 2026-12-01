package io.embrace.android.embracesdk.internal.capture.connectivity

/**
 * Type that an app's network connection is classified into.
 */
enum class ConnectionType(
    val openForDelivery: Boolean,
    val typeName: String,
) {
    Wifi(openForDelivery = true, typeName = "wifi"),
    Wan(openForDelivery = true, typeName = "wan"),
    Unknown(openForDelivery = true, typeName = "unknown"),
    None(openForDelivery = false, typeName = "none"),
}

fun ConnectionType.toOptimisticStatus() =
    when (this) {
        ConnectionType.Wifi -> OptimisticWifi
        ConnectionType.Wan -> OptimisticWan
        ConnectionType.Unknown -> OptimisticUnknown
        ConnectionType.None -> ConnectivityStatus.None
    }
