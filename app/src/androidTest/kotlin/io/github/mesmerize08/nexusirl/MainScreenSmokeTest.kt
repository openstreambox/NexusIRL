package io.github.mesmerize08.nexusirl

import android.Manifest
import android.os.Build
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement

/**
 * Starts the app as a user would and opens every screen: catches crashes like the ones first
 * found on a real phone (opening the camera before the permission, black preview handling,
 * ending a stream). Runs on an emulator in CI (job "ui-tests"); never run it on a personal phone,
 * it changes the app's settings there.
 */
@RunWith(AndroidJUnit4::class)
class MainScreenSmokeTest {
    /** Grants the runtime permissions before the activity starts, as a user who tapped Allow. */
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

    private fun waitForMainScreen() {
        // No screen yet throws on a slow emulator: keep waiting then.
        compose.waitUntil(10_000) {
            runCatching { compose.onAllNodes(hasText(GO_LIVE)).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
        }
    }

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    @Test
    fun everyScreenOpensAndReturns() {
        waitForMainScreen()
        for (entry in listOf(
            "Streams",
            "Scenes",
            "Chat settings",
            "Edit",
            "Import and export settings",
            "Location",
            "Remote control",
            "Moblink",
            "Control another phone",
            "RTMP server",
        )) {
            compose.onNodeWithText(entry).performScrollTo().performClick()
            compose.waitForIdle()
            compose.onNodeWithText(GO_LIVE).assertDoesNotExist()
            back()
            waitForMainScreen()
        }
    }

    @Test
    fun rtmpServerCreateStreamMasksKeyAndAppearsInSceneCameraPicker() {
        val secretKey = "smoke-rtmp-key-99"
        waitForMainScreen()
        compose.onNodeWithText("RTMP server").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("unencrypted on the local network", substring = true).assertExists()
        compose.onNodeWithText("Add stream").performScrollTo().performClick()
        compose.waitForIdle()
        // New unsaved key in Create dialog can be edited directly without unlock.
        compose.onNodeWithText("Stream key").performTextClearance()
        compose.onNodeWithText("Stream key").performTextInput(secretKey)
        compose.onNodeWithText("Create").performClick()
        compose.waitForIdle()
        // Opened the created stream's detail page: publish URL masks the key and only the locked
        // password field holds the key value (never shown unmasked anywhere on screen).
        compose.onNodeWithText("Publish URLs").performScrollTo().assertExists()
        compose.onNodeWithText("/live/••••••", substring = true).assertExists()
        compose.onAllNodes(
            hasText(secretKey, substring = true) and !SemanticsMatcher.keyIsDefined(SemanticsProperties.Password),
        ).assertCountEquals(0)
        compose.onNodeWithText("Tap Show and confirm", substring = true).assertExists()
        back()
        compose.waitForIdle()
        compose.onNodeWithText("My stream").assertExists()
        back()
        waitForMainScreen()
        compose.onNodeWithText("Scenes").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Front").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Override microphone").performScrollTo().assertExists()
        // Open the Camera picker and assert the created RTMP stream appears in it.
        compose.onNode(
            hasText("Front") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button),
        ).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("My stream (RTMP)").performClick()
        compose.waitForIdle()
        back()
        compose.waitForIdle()
        back()
        waitForMainScreen()
    }

    @Test
    fun addAStreamThroughTheUi() {
        waitForMainScreen()
        compose.onNodeWithText("Streams").performScrollTo().performClick()
        compose.onNodeWithText("Add stream").performClick()
        compose.onNodeWithText("Name").performTextInput("CI test")
        compose.onNodeWithText("Stream URL").performTextInput("rtmp://127.0.0.1:1935/live/ci-secret-key")
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("CI test").assertExists()
        back()
        waitForMainScreen()
        // The summary shows the server, never the key.
        compose.onNodeWithText("rtmp://127.0.0.1:1935", substring = true).assertExists()
        compose.onNodeWithText("ci-secret-key", substring = true).assertDoesNotExist()
    }

    /** On for a new stream; once the streamer switched it off it is still off after saving. */
    @Test
    fun rtmpAdaptiveBitrateCanBeSwitchedOff() {
        waitForMainScreen()
        compose.onNodeWithText("Streams").performScrollTo().performClick()
        compose.onNodeWithText("Add stream").performClick()
        compose.onNodeWithText("Name").performTextInput("RTMP test")
        compose.onNodeWithText("Stream URL").performTextInput("rtmp://127.0.0.1:1935/live/key")
        compose.onNodeWithText("Adaptive bitrate").performScrollTo()
        beside("Adaptive bitrate", isToggleable()).assertIsOn().performClick()
        beside("Adaptive bitrate", isToggleable()).assertIsOff()
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("RTMP test").performScrollTo()
        beside("RTMP test", hasText("Edit")).performClick()
        compose.onNodeWithText("Adaptive bitrate").performScrollTo()
        beside("Adaptive bitrate", isToggleable()).assertIsOff()
    }

    /** The node in the same row as [label]: a row does not link its parts for accessibility services. */
    private fun beside(label: String, matcher: SemanticsMatcher): SemanticsNodeInteraction {
        val row = compose.onNodeWithText(label).fetchSemanticsNode().boundsInRoot.center.y
        val nodes = compose.onAllNodes(matcher)
        val index = nodes.fetchSemanticsNodes().indexOfFirst { row in it.boundsInRoot.top..it.boundsInRoot.bottom }
        assertTrue("nothing beside $label", index >= 0)
        return nodes[index]
    }

    private companion object {
        const val GO_LIVE = "Go live"
    }
}
