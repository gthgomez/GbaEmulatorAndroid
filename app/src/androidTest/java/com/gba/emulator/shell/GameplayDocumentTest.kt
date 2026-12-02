package com.gba.emulator.shell

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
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
        val service = automation.serviceInfo
        service.flags = service.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        automation.serviceInfo = service
        val fileTag = UUID.randomUUID().toString().take(8)
        val invalidName = "invalid-$fileTag.gba"
        val validName = "video-$fileTag.gba"
        val invalid = createDownload(invalidName, byteArrayOf(0, 1))
        val priorRotation = if (Settings.System.getInt(context.contentResolver,
                Settings.System.ACCELEROMETER_ROTATION, 1) == 1) UiAutomation.ROTATION_UNFREEZE
            else Settings.System.getInt(context.contentResolver, Settings.System.USER_ROTATION, 0)
        var valid: Uri? = null
        var rotated = false
        try {
            valid = createDownload(validName, bitmapRom())
            launchApp()
            chooseDocument(invalidName)
            val invalidMessage = context.getString(R.string.status_rom_load_failed, RomValidator.ValidationError.TooSmall.message)
            requireNode("invalid ROM size error") { it.text?.toString() == invalidMessage }
            chooseDocument(validName)
            requireNode("game title") { it.text?.toString() == "PERSISTTEST" }
            requirePresentedBars()

            click("2× playback") { it.contentDescription?.toString() == "Play at double speed, 2 times" }
            requireNode("fast-forward indicator") { it.text?.toString() in listOf("2×", "2x") }
            tap("A Button", holdMillis = 200) { it.contentDescription?.toString() == "A Button" }
            requirePresentedBars(first = Color.GREEN)
            tap("D-pad Up", holdMillis = 200) { it.contentDescription?.toString() == "D-pad Up" }
            requirePresentedBars(first = Color.GREEN, second = Color.YELLOW)
            click("Restart") { it.contentDescription?.toString() == "Restart" }
            requirePresentedBars()
            gamepadKey(KeyEvent.KEYCODE_BUTTON_A)
            requirePresentedBars(first = Color.GREEN)
            gamepadKey(KeyEvent.KEYCODE_DPAD_UP)
            requirePresentedBars(first = Color.GREEN, second = Color.YELLOW)

            click("Restart before backgrounding") { it.contentDescription?.toString() == "Restart" }
            requirePresentedBars()
            gamepadKey(KeyEvent.KEYCODE_BUTTON_A)
            requirePresentedBars(first = Color.GREEN)
            val appTask = checkNotNull(context.getSystemService(ActivityManager::class.java))
                .appTasks.first { it.taskInfo.topActivity?.packageName == context.packageName }
            assertTrue("The app could not be backgrounded", automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            awaitActivityStage(Stage.STOPPED)
            appTask.moveToFront()
            awaitActivityStage(Stage.RESUMED)
            requireNode("game after app resume") { it.text?.toString() == "PERSISTTEST" }
            requirePresentedBars(first = Color.GREEN)
            gamepadKey(KeyEvent.KEYCODE_DPAD_UP)
            requirePresentedBars(first = Color.GREEN, second = Color.YELLOW)

            rotated = automation.setRotation(UiAutomation.ROTATION_FREEZE_90)
            assertTrue("The test display could not rotate", rotated)
            requirePresentedBars(landscape = true, first = Color.GREEN, second = Color.YELLOW)
            click("Restart in landscape") { it.contentDescription?.toString() == "Restart" }
            requirePresentedBars(landscape = true)
            tap("landscape A", 200) { it.contentDescription?.toString() == "A Button" }
            requirePresentedBars(landscape = true, first = Color.GREEN)
            tap("landscape Up", 200) { it.contentDescription?.toString() == "D-pad Up" }
            requirePresentedBars(landscape = true, first = Color.GREEN, second = Color.YELLOW)

            gamepadKey(KeyEvent.KEYCODE_BUTTON_START) {
                requirePresentedBars(landscape = true, first = Color.MAGENTA, second = Color.YELLOW)
            }
            requirePresentedBars(landscape = true, first = Color.GREEN, second = Color.YELLOW)
            gamepadKey(KeyEvent.KEYCODE_BUTTON_B)
            awaitGuestStop()
            tap("A while stopped", 200) { it.contentDescription?.toString() == "A Button" }
            gamepadKey(KeyEvent.KEYCODE_DPAD_UP)
            click("Restart stopped guest") { it.contentDescription?.toString() == "Restart" }
            requirePresentedBars(landscape = true)
            // A fresh input and its release distinguish the running guest from a retained surface.
            gamepadKey(KeyEvent.KEYCODE_BUTTON_START) {
                requirePresentedBars(landscape = true, first = Color.MAGENTA)
            }
            requirePresentedBars(landscape = true)
        } finally {
            if (rotated) automation.setRotation(priorRotation)
            context.contentResolver.delete(invalid, null, null)
            valid?.let { context.contentResolver.delete(it, null, null) }
        }
    }

    private fun awaitActivityStage(stage: Stage) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        do {
            var reached = false
            instrumentation.runOnMainSync {
                reached = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(stage)
                    .any { it is MainActivity }
            }
            if (reached) return
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("MainActivity did not reach $stage")
    }

    private fun awaitGuestStop() {
        // The landscape status panel can be scrolled offscreen. Bind the stop to this
        // process and the exact address of the cartridge's intentional unsupported ARM instruction.
        val deadline = SystemClock.uptimeMillis() + 12_000
        val expected = "Stopped (UnsupportedInstruction) at PC 0x8000078"
        var log: String
        do {
            val output = automation.executeShellCommand("logcat -d --pid ${android.os.Process.myPid()} -s FlowframeEmu:I")
            log = android.os.ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().use { it.readText() }
            if (expected in log) return
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Missing guest stop at its deliberate ARM trap. ${log.takeLast(2000)}")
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
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
            val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            check(resolver.update(uri, published, null, null) == 1) { "Could not publish the test download" }
            return uri
        } catch (failure: Exception) {
            resolver.delete(uri, null, null)
            throw failure
        }
    }

    private fun chooseDocument(name: String) {
        click("Open ROM") { it.text?.toString() == "Open ROM" }
        fun downloadsBreadcrumb(node: AccessibilityNodeInfo) =
            node.viewIdResourceName?.substringAfterLast('/') == "breadcrumb_text" && node.text?.toString() == "Downloads"
        if (awaitNode(500, ::downloadsBreadcrumb) == null) {
            click("document location menu") {
                it.contentDescription?.toString() in listOf("Show roots", "Open navigation drawer")
            }
            requireNode("document location drawer") { it.viewIdResourceName?.substringAfterLast('/') == "roots_list" }
            automation.waitForIdle(500, 5_000)
            tap("Downloads location") { node ->
                node.text?.toString() == "Downloads" && generateSequence(node.parent) { it.parent }
                    .any { it.viewIdResourceName?.substringAfterLast('/') == "roots_list" }
            }
            requireNode("Downloads breadcrumb", ::downloadsBreadcrumb)
        }
        automation.waitForIdle(300, 5_000)
        val title = requireNode(name) { it.text?.toString() == name }
        // DocumentsUI handles accessibility activation on the RecyclerView item itself.
        // The filename and thumbnail are separate descendants in its grid layout.
        val row = generateSequence(title) { it.parent }
            .first { it.viewIdResourceName?.substringAfterLast('/') == "item_root" }
        assertTrue("Could not activate document $name", row.isEnabled && row.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        // Some document providers select a row first and require a separate Open action.
        fun confirm(node: AccessibilityNodeInfo): Boolean = node.isEnabled &&
            (node.viewIdResourceName?.substringAfterLast('/') == "action_menu_select" ||
                node.text?.toString()?.lowercase() in setOf("open", "select", "allow"))
        val returnedOrConfirm = requireNode("return from the document picker") {
            it.packageName == context.packageName || confirm(it)
        }
        if (returnedOrConfirm.packageName != context.packageName) {
            click("confirm document selection", ::confirm)
        }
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
        checkNotNull(awaitNode(10_000, predicate)) {
            "Could not find $description. ${windowControls()}"
        }

    private fun windowControls(): String {
        val root = automation.rootInActiveWindow ?: return "No active window"
        val controls = linkedSetOf<String>()
        fun inspect(node: AccessibilityNodeInfo?) {
            if (node == null || controls.size >= 60) return
            val id = node.viewIdResourceName?.substringAfterLast('/')
            if (id != null && node.isVisibleToUser) {
                controls += "$id(enabled=${node.isEnabled},selected=${node.isSelected})"
            }
            for (i in 0 until node.childCount) inspect(node.getChild(i))
        }
        inspect(root)
        return "Window ${root.packageName} controls $controls"
    }

    private fun click(description: String, predicate: (AccessibilityNodeInfo) -> Boolean) {
        var node: AccessibilityNodeInfo? = requireNode(description, predicate)
        while (node != null && !node.isClickable) node = node.parent
        assertTrue("Click did not reach $description", node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
    }

    private fun tap(description: String, holdMillis: Int = 0, predicate: (AccessibilityNodeInfo) -> Boolean) {
        val bounds = Rect()
        requireNode(description, predicate).getBoundsInScreen(bounds)
        check(bounds.width() > 0 && bounds.height() > 0) { "$description has no visible bounds" }
        val x = bounds.centerX()
        val y = bounds.centerY()
        val command = if (holdMillis > 0) {
            "input swipe $x $y $x $y $holdMillis"
        } else {
            "input tap $x $y"
        }
        android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
    }

    private fun requirePresentedBars(landscape: Boolean = false, first: Int = Color.RED, second: Int = Color.BLUE) {
        val deadline = SystemClock.uptimeMillis() + 12_000
        var firstCount = 0
        var secondCount = 0
        do {
            val image = automation.takeScreenshot()
            if (image != null) {
                var firstPixels = 0
                var secondPixels = 0
                if (!landscape || image.width > image.height) {
                    val row = IntArray(image.width)
                    for (y in 0 until image.height step 2) {
                        image.getPixels(row, 0, row.size, 0, y, row.size, 1)
                        for (pixel in row) {
                            if (matchesColor(pixel, first)) ++firstPixels
                            if (matchesColor(pixel, second)) ++secondPixels
                        }
                        if (firstPixels > 3000 && secondPixels > 3000) break
                    }
                }
                image.recycle()
                firstCount = firstPixels
                secondCount = secondPixels
                if (firstPixels > 3000 && secondPixels > 3000) return
            }
            SystemClock.sleep(150)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Mode 3 surface expected colours ${first.toUInt().toString(16)} and ${second.toUInt().toString(16)}, " +
            "last sampled counts $firstCount and $secondCount, landscape=$landscape. ${windowControls()}")
    }

    private fun matchesColor(pixel: Int, expected: Int): Boolean =
        kotlin.math.abs(Color.red(pixel) - Color.red(expected)) < 48 &&
            kotlin.math.abs(Color.green(pixel) - Color.green(expected)) < 48 &&
            kotlin.math.abs(Color.blue(pixel) - Color.blue(expected)) < 48

    private fun gamepadKey(code: Int, whileHeld: () -> Unit = {}) {
        val start = SystemClock.uptimeMillis()
        fun send(action: Int) {
            val event = KeyEvent(start, SystemClock.uptimeMillis(), action, code, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_GAMEPAD)
            assertTrue("Controller event did not reach the test display", automation.injectInputEvent(event, true))
        }
        send(KeyEvent.ACTION_DOWN)
        try {
            SystemClock.sleep(200)
            whileHeld()
        } finally {
            send(KeyEvent.ACTION_UP)
        }
    }

    private fun bitmapRom(): ByteArray {
        val rom = SyntheticRom.buildPersistenceTestRom()
        // Draw alternating Mode 3 pixels and latch colour changes from real GBA keypad input.
        // The header and synthetic SRAM identifier are retained from the Android test ROM.
        val program = listOf(
            0xE3A00301u, 0xE3A01B01u, 0xE2811003u, 0xE1C010B0u,
            0xE3A02406u, 0xE3A0301Fu, 0xE3A04B1Fu, 0xE3A05000u,
            0xE3A08301u, 0xE2888E13u,              // r8 = KEYINPUT at 0x04000130
            // Poll before each pixel pair so a real press can latch during a redraw.
            0xE1D810B0u,                           // ldrh r1, [r8] (word 10)
            0xE3110001u, 0x03A03E3Eu,              // tst A, moveq r3, #0x03E0
            0xE3110040u, 0x03A04E3Eu, 0x0384401Fu, // tst Up, r4 = 0x03FF
            0xE3110002u, 0x0A00000Bu,              // B branches to the unsupported opcode at word 30
            0xE1A06003u, 0xE3110008u,              // normally use r3; test Start
            0x03A06B1Fu, 0x0386601Fu,              // magenta (0x7C1F) only while Start is held
            0xE0C260B2u, 0xE0C240B2u, 0xE2855004u, 0xE3550B4Bu,
            0x1AFFFFEEu,                           // bne word 10
            0xE3A02406u, 0xE3A05000u, 0xEAFFFFEBu, // reset VRAM cursor/count and redraw (word 10)
            0xEC000000u,                           // same explicit unsupported ARM opcode as program_harness_test

        )
        val buffer = ByteBuffer.wrap(rom).order(ByteOrder.LITTLE_ENDIAN)
        program.forEach { buffer.putInt(it.toInt()) }
        return rom
    }
}
