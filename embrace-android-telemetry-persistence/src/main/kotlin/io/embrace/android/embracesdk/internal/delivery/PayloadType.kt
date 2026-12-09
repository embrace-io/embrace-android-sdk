package io.embrace.android.embracesdk.internal.delivery

enum class PayloadType(
    val value: String,
    val filenameComponent: String,
) {
    Session("ux.session", "session"),
    Log("sys.log", "log"),
    JvmCrash("sys.android.crash", "crash"),
    NativeCrash("sys.android.native_crash", "native"),
    ReactNativeCrash("sys.android.react_native_crash", "react"),
    FlutterException("sys.flutter_exception", "flutter"),
    Aei("sys.exit", "aei"),
    Exception("sys.exception", "exception"),
    NetworkCapture("sys.network_capture", "network"),
    SdkError("sys.internal", "internal"),
    Attachment("attachment", "attachment"),
    Unknown("unknown", "unknown"),
    ;

    companion object {

        private val filenameMap = PayloadType.entries.associateBy { it.filenameComponent }

        fun fromValue(value: String?): PayloadType {
            return PayloadType.entries.firstOrNull { it.value == value } ?: Unknown
        }

        fun fromFilenameComponent(component: String): PayloadType = filenameMap[component] ?: Unknown
    }
}
