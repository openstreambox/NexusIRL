package io.github.mesmerize08.nexusirl

import android.Manifest
import android.os.Build
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mesmerize08.nexusirl.dji.DjiPermissions
import io.github.mesmerize08.nexusirl.settings.DjiPeripheralId
import io.github.mesmerize08.nexusirl.settings.QuickButtonType
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDevice
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceModel
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceUrlType
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDevices
import io.github.mesmerize08.nexusirl.settings.SettingsRtmpServerStream
import io.github.mesmerize08.nexusirl.stream.StreamController
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import java.util.UUID

/**
 * Verifies the DJI devices screens, scanner without Bluetooth hardware (or permission prompt flow),
 * foreign iOS peripheral ID warning, secret masking, and the DJI devices quick button on the emulator.
 */
@RunWith(AndroidJUnit4::class)
class DjiDevicesUiTest {
    private val permissions = TestRule { base: Statement, _: Description ->
        object : Statement() {
            override fun evaluate() {
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                val packageName = instrumentation.targetContext.packageName
                listOfNotNull(
                    Manifest.permission.CAMERA,
                    Manifest.permission.RECORD_AUDIO,
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.POST_NOTIFICATIONS else null,
                ).forEach { instrumentation.uiAutomation.grantRuntimePermission(packageName, it) }
                base.evaluate()
            }
        }
    }
    private val compose = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(permissions).around(compose)

    @After
    fun cleanUpDjiDevices() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        StreamController.settings(context).update { db ->
            db.copy(djiDevices = SettingsDjiDevices())
        }
    }

    private fun waitForMainScreen() {
        compose.waitUntil(10_000) {
            runCatching { compose.onAllNodes(hasText("Go live")).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
        }
    }

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    @Test
    fun djiScreensForeignDeviceSecretsMaskingAndScannerWithoutHardware() {
        waitForMainScreen()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = StreamController.settings(context)
        val rtmpStream = SettingsRtmpServerStream(name = "DJI Cam", streamKey = "dji-ingest-secret-42")
        val foreignDevice = SettingsDjiDevice(
            name = "iPhone OA4",
            bluetoothPeripheralName = "OsmoAction4-iOS",
            bluetoothPeripheralId = UUID.fromString("12345678-1234-1234-1234-1234567890AB"),
            wifiSsid = "StudioHotspot",
            wifiPassword = "wifi-secret-value-77",
            rtmpUrlType = SettingsDjiDeviceUrlType.SERVER,
            serverRtmpStreamId = rtmpStream.id,
            model = SettingsDjiDeviceModel.OSMO_ACTION_4,
        )
        val localDevice = SettingsDjiDevice(
            name = "Android OA4",
            bluetoothPeripheralName = "OsmoAction4-Android",
            bluetoothPeripheralId = DjiPeripheralId.fromMacAddress("AA:BB:CC:DD:EE:FF"),
            wifiSsid = "StudioHotspot",
            wifiPassword = "wifi-secret-value-88",
            rtmpUrlType = SettingsDjiDeviceUrlType.CUSTOM,
            customRtmpUrl = "rtmp://example.com:1935/live/custom-secret-99",
            model = SettingsDjiDeviceModel.OSMO_ACTION_4,
        )
        store.update { db ->
            db.copy(
                rtmpServer = db.rtmpServer.copy(enabled = false, streams = db.rtmpServer.streams + rtmpStream),
                djiDevices = SettingsDjiDevices(devices = listOf(foreignDevice, localDevice)),
                quickButtons = db.quickButtons.map {
                    if (it.type == QuickButtonType.DJI_DEVICES) it.copy(enabled = false) else it
                },
            )
        }
        compose.waitForIdle()

        // 1. Open DJI devices via the main screen button.
        compose.onNodeWithText("DJI devices").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("iPhone OA4").assertExists()
        compose.onNodeWithText("Pick again", substring = true).assertExists()

        // 2. Open the foreign iOS device: warning shown, Start disabled, Wi-Fi password masked, RTMP server warning shown.
        compose.onNodeWithText("iPhone OA4").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("paired on another phone", substring = true).performScrollTo().assertExists()
        compose.onNodeWithText("RTMP server is not enabled", substring = true).performScrollTo().assertExists()
        compose.onNodeWithText("Start live stream").performScrollTo().assertIsNotEnabled()
        compose.onAllNodes(
            hasText("wifi-secret-value-77", substring = true) and !SemanticsMatcher.keyIsDefined(SemanticsProperties.Password),
        ).assertCountEquals(0)
        back()
        compose.waitForIdle()

        // 3. Open Android OA4: verify custom RTMP URL validation rejects a bare key and accepts rtmp://.
        compose.onNodeWithText("Android OA4").performClick()
        compose.waitForIdle()
        compose.onAllNodes(hasText("Show")).fetchSemanticsNodes().let { nodes ->
            if (nodes.isNotEmpty()) {
                compose.onAllNodes(hasText("Show"))[0].performScrollTo().performClick()
                compose.waitForIdle()
            }
        }
        compose.onNode(hasText("URL") and hasSetTextAction()).performScrollTo().performTextClearance()
        compose.onNode(hasText("URL") and hasSetTextAction()).performTextInput("bare-secret-key")
        compose.waitForIdle()
        compose.onNodeWithText("Enter a valid rtmp:// or rtmps:// URL", substring = true).performScrollTo().assertExists()
        compose.onNode(hasText("URL") and hasSetTextAction()).performTextClearance()
        compose.onNode(hasText("URL") and hasSetTextAction()).performTextInput("rtmp://example.com:1935/live/valid-key")
        compose.waitForIdle()
        compose.onAllNodes(hasText("Enter a valid rtmp:// or rtmps:// URL", substring = true)).assertCountEquals(0)
        compose.onAllNodes(hasText("Save")).fetchSemanticsNodes().let { saveNodes ->
            compose.onAllNodes(hasText("Save"))[saveNodes.lastIndex].performScrollTo().assertIsEnabled()
        }
        back()
        compose.waitForIdle()

        // 4. Open Create -> Select device -> assert actual hardware/permission scanner outcome (not just help text).
        compose.onNodeWithText("Create").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Select device").performClick()
        compose.waitForIdle()
        when {
            !DjiPermissions.hasBleHardware(context) -> {
                compose.onNodeWithText("Bluetooth Low Energy is not available", substring = true).assertExists()
                compose.onAllNodes(hasText("Scanning for DJI cameras", substring = true)).assertCountEquals(0)
            }
            !DjiPermissions.hasScanPermissions(context) -> {
                val expectedPrompt = if (DjiPermissions.requiresLocationForScan()) {
                    "Location permission is needed"
                } else {
                    "Bluetooth permission is needed"
                }
                compose.onNodeWithText(expectedPrompt, substring = true).assertExists()
                compose.onNodeWithText("Grant permission").assertExists()
            }
            !DjiPermissions.isBluetoothEnabled(context) -> {
                compose.onNodeWithText("Bluetooth is turned off", substring = true).assertExists()
            }
            else -> {
                compose.onNodeWithText("Scanning for DJI cameras", substring = true).assertExists()
            }
        }
        if (!DjiPermissions.requiresLocationForScan()) {
            compose.onAllNodes(hasText("Location permission is needed", substring = true)).assertCountEquals(0)
        }
        back()
        compose.waitForIdle()
        back()
        compose.waitForIdle()
        back()
        waitForMainScreen()

        // 5. Enable the DJI devices quick button and open its dialog.
        store.update { db ->
            db.copy(
                quickButtons = db.quickButtons.map {
                    if (it.type == QuickButtonType.DJI_DEVICES) it.copy(enabled = true) else it
                },
            )
        }
        compose.waitForIdle()
        compose.onAllNodes(hasText("DJI devices"))[0].performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Android OA4").assertExists()
        compose.onNodeWithText("Close").performClick()
        compose.waitForIdle()
    }
}
