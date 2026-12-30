package io.github.mesmerize08.nexusirl.chat

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidSpeechAudioPolicyTest {
    @Test
    fun api33RouteConfirmationRequiresAllRoutedOutputsToBeBluetooth() {
        val api33 = Build.VERSION_CODES.TIRAMISU
        // Bluetooth headset connected, but Android routes speech to built-in speaker -> NOT confirmed.
        assertFalse(BluetoothOutputRoute.isConfirmedApi33(listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER), api33))
        // Mixed Bluetooth + speaker route -> fail closed.
        assertFalse(
            BluetoothOutputRoute.isConfirmedApi33(
                listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
                api33,
            ),
        )
        // Empty route -> fail closed.
        assertFalse(BluetoothOutputRoute.isConfirmedApi33(emptyList(), api33))
        // Confirmed Bluetooth A2DP / BLE headset route -> allowed.
        assertTrue(BluetoothOutputRoute.isConfirmedApi33(listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP), api33))
        assertTrue(BluetoothOutputRoute.isConfirmedApi33(listOf(AudioDeviceInfo.TYPE_BLE_HEADSET), api33))
    }

    @Test
    fun legacyRouteConfirmationFailsClosedWhenUnconfirmedOrAmbiguous() {
        val api30 = Build.VERSION_CODES.R
        val btConnected = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        // BT connected, but neither A2DP nor SCO active -> fail closed.
        assertFalse(
            BluetoothOutputRoute.isConfirmedLegacy(
                connectedOutputTypes = btConnected,
                bluetoothA2dpOn = false,
                bluetoothScoOn = false,
                speakerphoneOn = false,
                sdkInt = api30,
            ),
        )
        // Speakerphone forced on -> fail closed.
        assertFalse(
            BluetoothOutputRoute.isConfirmedLegacy(
                connectedOutputTypes = btConnected,
                bluetoothA2dpOn = true,
                bluetoothScoOn = false,
                speakerphoneOn = true,
                sdkInt = api30,
            ),
        )
        // Wired headset also plugged in -> route is ambiguous on API 29-32, fail closed.
        assertFalse(
            BluetoothOutputRoute.isConfirmedLegacy(
                connectedOutputTypes = btConnected + AudioDeviceInfo.TYPE_WIRED_HEADSET,
                bluetoothA2dpOn = true,
                bluetoothScoOn = false,
                speakerphoneOn = false,
                sdkInt = api30,
            ),
        )
        // BT connected, A2DP active, no speakerphone, no competing wired/USB output -> confirmed.
        assertTrue(
            BluetoothOutputRoute.isConfirmedLegacy(
                connectedOutputTypes = btConnected,
                bluetoothA2dpOn = true,
                bluetoothScoOn = false,
                speakerphoneOn = false,
                sdkInt = api30,
            ),
        )
    }

    @Test
    fun transientAudioFocusTreatsExceptionAsRefusalAndReleasesEveryTime() {
        var abandonCalls = 0
        val throwingFocus = TransientAudioFocus(
            request = { throw SecurityException("focus service unavailable") },
            abandon = { abandonCalls += 1 },
        )
        assertFalse(throwingFocus.acquire(), "An exception during requestAudioFocus must be treated as a refusal")
        assertFalse(throwingFocus.isHeld)
        throwingFocus.release()
        assertEquals(0, abandonCalls)

        val deniedFocus = TransientAudioFocus(
            request = { AudioManager.AUDIOFOCUS_REQUEST_FAILED },
            abandon = { abandonCalls += 1 },
        )
        assertFalse(deniedFocus.acquire())
        assertFalse(deniedFocus.isHeld)

        var requests = 0
        val grantedFocus = TransientAudioFocus(
            request = {
                requests += 1
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            },
            abandon = { abandonCalls += 1 },
        )
        assertTrue(grantedFocus.acquire())
        assertTrue(grantedFocus.isHeld)
        grantedFocus.release()
        assertFalse(grantedFocus.isHeld)
        assertEquals(1, abandonCalls)
        // Re-acquiring for the next utterance requests focus cleanly again.
        assertTrue(grantedFocus.acquire())
        assertEquals(2, requests)
        grantedFocus.release()
        assertEquals(2, abandonCalls)
    }
}
