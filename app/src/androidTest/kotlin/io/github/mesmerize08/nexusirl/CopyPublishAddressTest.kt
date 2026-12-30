package io.github.mesmerize08.nexusirl

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mesmerize08.nexusirl.settings.SettingsRtmpServerStream
import io.github.mesmerize08.nexusirl.stream.StreamController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement

/**
 * An address holds the stream key: with a screen lock set, copying it asks for the lock first.
 * Sets a PIN for the test and removes it again, so it only runs on an emulator without one.
 */
@RunWith(AndroidJUnit4::class)
class CopyPublishAddressTest {
    /** Before the activity starts: skips a real phone, and grants the permissions it would ask for. */
    private val preparation = TestRule { base: Statement, _: Description ->
        object : Statement() {
            override fun evaluate() {
                assumeTrue("only on an emulator without a screen lock", Build.HARDWARE == "ranchu" && !keyguard.isDeviceSecure)
                listOfNotNull(
                    Manifest.permission.CAMERA,
                    Manifest.permission.RECORD_AUDIO,
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.POST_NOTIFICATIONS else null,
                ).forEach { instrumentation.uiAutomation.grantRuntimePermission(context.packageName, it) }
                try {
                    base.evaluate()
                } finally {
                    shell("locksettings clear --old $PIN")
                }
            }
        }
    }
    private val compose = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(preparation).around(compose)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val stream = SettingsRtmpServerStream(name = "Copy test", streamKey = KEY)

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use {
            it.readText()
        }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("timed out: $what")
            Thread.sleep(50)
        }
    }

    /** Only the app with the focus may read the clipboard. */
    private fun hasFocus() = compose.activity.hasWindowFocus()

    private fun clip(): String? = clipboard.primaryClip?.getItemAt(0)?.text?.toString()

    private fun tapCopy() {
        compose.onAllNodesWithText("Copy").onFirst().performScrollTo().performClick()
        compose.waitForIdle()
    }

    /** The first Back may only close the keyboard of the PIN field, so it is repeated until the app is back. */
    private fun cancelScreenLock() {
        var pressed = 0L
        waitUntil("the app is back after cancelling") {
            if (!hasFocus() && System.nanoTime() - pressed > 2_000_000_000) {
                instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                pressed = System.nanoTime()
            }
            hasFocus()
        }
    }

    @After
    fun tearDown() {
        compose.runOnUiThread {
            clipboard.clearPrimaryClip()
            StreamController.settings(context).update { db ->
                db.copy(rtmpServer = db.rtmpServer.copy(streams = db.rtmpServer.streams.filterNot { it.id == stream.id }))
            }
        }
    }

    @Test
    fun copyingTheAddressOfASavedKeyAsksForTheScreenLock() {
        compose.waitUntil(10_000) {
            runCatching { compose.onAllNodes(hasText("Go live")).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
        }
        shell("locksettings set-pin $PIN")
        assertTrue("the emulator took no screen lock", keyguard.isDeviceSecure)
        compose.runOnUiThread {
            StreamController.settings(context).update { db ->
                db.copy(rtmpServer = db.rtmpServer.copy(streams = db.rtmpServer.streams + stream))
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("test", NOTHING))
        }
        compose.onNodeWithText("RTMP server").performScrollTo().performClick()
        compose.onNodeWithText(stream.name).performScrollTo().performClick()

        tapCopy()
        waitUntil("the screen lock is asked for") { !hasFocus() }
        cancelScreenLock()
        assertEquals("copied without the screen lock", NOTHING, clip())

        tapCopy()
        waitUntil("the screen lock is asked for again") { !hasFocus() }
        Thread.sleep(1_500) // The PIN field takes text once the prompt has settled.
        shell("input text $PIN")
        shell("input keyevent KEYCODE_ENTER")
        waitUntil("the app is back after the PIN") { hasFocus() }
        waitUntil("the address with the key is copied") { clip()?.endsWith("/live/$KEY") == true }
    }

    private companion object {
        const val PIN = "2580"
        const val KEY = "copy-test-key-31"
        const val NOTHING = "nothing copied"
    }
}
