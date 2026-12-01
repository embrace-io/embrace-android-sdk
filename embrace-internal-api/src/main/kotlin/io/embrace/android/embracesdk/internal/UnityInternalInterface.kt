package io.embrace.android.embracesdk.internal

/**
 * Provides an internal interface to Embrace that is intended for use by the Embrace Unity SDK as its
 * sole source of communication with the Android SDK.
 * @suppress
 */
interface UnityInternalInterface : EmbraceInternalInterface {

    /**
     * Sets the Unity build GUID. Null or empty values are ignored.
     * @suppress
     */
    fun setUnityBuildGuid(buildGuid: String?)
}
