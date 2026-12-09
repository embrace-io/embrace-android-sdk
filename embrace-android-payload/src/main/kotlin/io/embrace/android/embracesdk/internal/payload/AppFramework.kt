package io.embrace.android.embracesdk.internal.payload

/**
 * The frameworks in use by the app. Previous name: a.f
 *
 * Values: Native,ReactNative,Unity,Flutter
 */
enum class AppFramework(val value: Int) {
    Native(1),
    ReactNative(2),
    Unity(3),
    Flutter(4),
    ;

    companion object {

        fun fromInt(type: Int): AppFramework? = values().associateBy(AppFramework::value)[type]

        fun fromString(type: String?): AppFramework? = when (type) {
            "react_native" -> ReactNative
            "unity" -> Unity
            "flutter" -> Flutter
            "native" -> Native
            else -> null
        }
    }
}
