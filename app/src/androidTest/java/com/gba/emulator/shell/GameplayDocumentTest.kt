package com.gba.emulator.shell

import android.accessibilityservice.AccessibilityService
import android.app.UiAutomation
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class GameplayDocumentTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val automation get() = instrumentation.uiAutomation

    @Test
    fun rejectsInvalidDocumentAndPlaysSyntheticBitmapThroughSystemPicker() {
        val fileTag = UUID.randomUUID().toString().take(8)
        val invalidName = "invalid-$fileTag.gba"
        val validName = "video-$fileTag.gba"
        val invalid = createDownload(invalidName, byteArrayOf(0, 1))
        var valid: Uri? = null
        try {
            valid = createDownload(validName, bitmapRom())
            launchApp()
            chooseDocument(invalidName)
            requireNode("invalid ROM error") { it.text?.toString()?.contains("Could not load ROM") == true }
            chooseDocument(validName)
            requireNode("game title") { it.text?.toString() == "PERSISTTEST" }
            requirePresentedBars()

            click("2× playback") { it.contentDescription?.toString() == "Play at double speed, 2 times" }
            requireNode("fast-forward indicator") { it.text?.toString() in listOf("2×", "2x") }
            tap("A Button") { it.contentDescription?.toString() == "A Button" }
            tap("D-pad Up") { it.contentDescription?.toString() == "D-pad Up" }
            click("Restart") { it.contentDescription?.toString() == "Restart" }
            requirePresentedBars()

            assertTrue("The app could not be backgrounded", automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            SystemClock.sleep(750)
            val relaunch = checkNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            instrumentation.startActivitySync(relaunch)
            requireNode("game after app resume") { it.text?.toString() == "PERSISTTEST" }

            assertTrue("The test display could not rotate", automation.setRotation(UiAutomation.ROTATION_FREEZE_90))
            requirePresentedBars(landscape = true)
        } finally {
            automation.setRotation(UiAutomation.ROTATION_UNFREEZE)
            context.contentResolver.delete(invalid, null, null)
            valid?.let { context.contentResolver.delete(it, null, null) }
        }
    }

    private fun launchApp() {
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        instrumentation.startActivitySync(intent)
    }

    private fun createDownload(name: String, bytes: ByteArray): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
            return uri
        } catch (failure: Exception) {
            resolver.delete(uri, null, null)
            throw failure
        }
    }

    private fun chooseDocument(name: String) {
        click("Open ROM") { it.text?.toString() == "Open ROM" }
        if (awaitNode(2500) { it.text?.toString() == name } == null) {
            click("document location menu") {
                it.contentDescription?.toString() in listOf("Show roots", "Open navigation drawer")
            }
            click("Downloads") { it.text?.toString() == "Downloads" }
        }
        click(name) { it.text?.toString() == name }
    }

    private fun findNode(
        node: AccessibilityNodeInfo?,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        if (node == null || !node.isVisibleToUser) return null
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            findNode(node.getChild(i), predicate)?.let { return it }
        }
        return null
    }

    private fun awaitNode(timeout: Long, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val deadline = SystemClock.uptimeMillis() + timeout
        do {
            findNode(automation.rootInActiveWindow, predicate)?.let { return it }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        return null
    }

    private fun requireNode(description: String, predicate: (AccessibilityNodeInfo) -> Boolean) =
        checkNotNull(awaitNode(10_000, predicate)) { "Could not find $description" }

    private fun click(description: String, predicate: (AccessibilityNodeInfo) -> Boolean) {
        var node: AccessibilityNodeInfo? = requireNode(description, predicate)
        while (node != null && !node.isClickable) node = node.parent
        assertTrue("Click did not reach $description", node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
    }

    private fun tap(description: String, predicate: (AccessibilityNodeInfo) -> Boolean) {
        val bounds = Rect()
        requireNode(description, predicate).getBoundsInScreen(bounds)
        check(bounds.width() > 0 && bounds.height() > 0) { "$description has no visible bounds" }
        automation.executeShellCommand("input tap ${bounds.centerX()} ${bounds.centerY()}").use { }
    }

    private fun requirePresentedBars(landscape: Boolean = false) {
        val deadline = SystemClock.uptimeMillis() + 12_000
        do {
            val image = automation.takeScreenshot()
            if (image != null) {
                var red = 0
                var blue = 0
                if (!landscape || image.width > image.height) {
                    for (y in 0 until image.height step 2) {
                        for (x in 0 until image.width) {
                            val pixel = image.getPixel(x, y)
                            if (Color.green(pixel) < 48) {
                                if (Color.red(pixel) >= 200 && Color.blue(pixel) < 48) ++red
                                if (Color.blue(pixel) >= 200 && Color.red(pixel) < 48) ++blue
                            }
                        }
                    }
                }
                image.recycle()
                if (red > 3000 && blue > 3000) return
            }
            SystemClock.sleep(150)
        } while (SystemClock.uptimeMillis() < deadline)
        error("The presented surface never contained both colours of the legal Mode 3 fixture")
    }

    private fun bitmapRom(): ByteArray {
        val rom = SyntheticRom.buildPersistenceTestRom()
        // Same ARM program as the desktop synthetic-video fixture. The header
        // and fake SRAM identifier are retained from the Android test ROM.
        val program = listOf(
            0xE3A00301u, 0xE3A01B01u, 0xE2811003u, 0xE1C010B0u,
            0xE3A02406u, 0xE3A0301Fu, 0xE3A04B1Fu, 0xE3A05000u,
            0xE0C230B2u, 0xE0C240B2u, 0xE2855004u, 0xE3550B4Bu,
            0x1AFFFFFAu, 0xE1A00000u, 0xEAFFFFFDu,
        )
        val buffer = ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN)
        program.forEach { buffer.putInt(it.toInt()) }
        return rom
    }
}
