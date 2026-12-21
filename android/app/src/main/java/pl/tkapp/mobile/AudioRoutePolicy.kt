package pl.tkapp.mobile

import android.media.AudioDeviceInfo
import android.os.Build

/** A route that can be selected for an active SIP call. */
enum class CallAudioRoute(val label: String) {
    DEFAULT("Automatycznie"),
    SPEAKER("Głośnik"),
    BLUETOOTH("Bluetooth")
}

/** Pure fallback policy so route selection remains testable without Android hardware. */
object AudioRoutePolicy {
    fun fallback(
        requested: CallAudioRoute,
        available: Set<CallAudioRoute>
    ): CallAudioRoute? = when {
        requested in available -> requested
        CallAudioRoute.DEFAULT in available -> CallAudioRoute.DEFAULT
        CallAudioRoute.SPEAKER in available -> CallAudioRoute.SPEAKER
        CallAudioRoute.BLUETOOTH in available -> CallAudioRoute.BLUETOOTH
        else -> null
    }

    /** A2DP is media playback, not a legacy bidirectional SCO voice-call route. */
    fun isBluetoothVoiceDevice(type: Int, sdkInt: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (sdkInt >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET) ||
            (sdkInt >= Build.VERSION_CODES.P && type == AudioDeviceInfo.TYPE_HEARING_AID)
}
