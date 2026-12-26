package com.gba.emulator.shell

import android.accessibilityservice.AccessibilityService
import android.annotation.TargetApi
import android.app.Instrumentation
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.descendants
import com.gba.emulator.shell.ui.StateSlotsButton
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/** Run the production component on a private session before opening the picker. */
@TargetApi(29)
internal fun verifyOverwriteDismissal(activity: MainActivity, instrumentation: Instrumentation) {
    val root = Files.createTempDirectory(activity.cacheDir.toPath(), "slot-ui-").toFile()
    val store = CartridgeSaveStore(root)
    val session = EmulatorSession(store)
    val engine = GbaRuntimeBridge.nativeEngineIdentity().substringBefore(' ')
    val bytes = SyntheticRom.buildPersistenceTestRom()
    val game = RomLoader.LoadedRom(bytes, "slot.gba", "PERSISTTEST", bytes.size,
        RomValidator.validate(bytes).getOrThrow())
    val sha = game.sha256
    val slot = StateSlot.One
    fun state() = checkNotNull(session.encodeSaveState(sha)).bytes
    fun current() = checkNotNull(store.slots.read(sha, engine, slot))
    var overlay: ComposeView? = null
    try {
        assertEquals(GbaRuntimeBridge.RuntimeStatus.Ok, session.loadRom(game))
        assertTrue(checkNotNull(session.stepFrame()).frameComplete)
        session.saveSlot(sha, slot, null)
        val original = current()
        val earlier = state()
        assertTrue(checkNotNull(session.stepFrame()).frameComplete)
        val live = state()
        assertFalse(earlier.contentEquals(live))

        instrumentation.runOnMainSync {
            val view = ComposeView(activity)
            overlay = view
            view.setContent {
                MaterialTheme {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        StateSlotsButton(session, enabled = true) { error("Unexpected load") }
                    }
                }
            }
            activity.addContentView(view, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        val ui = SnapshotControls(activity, checkNotNull(overlay))
        ui.click("Snapshots & rewind")
        for (dismiss in listOf("Cancel", "Back")) {
            ui.click("Save")
            ui.requireTitle("Replace Slot 1?")
            if (dismiss == "Cancel") ui.click("Cancel")
            else assertTrue(instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            // Only the returned, idle list has an enabled Save action.
            ui.awaitEnabled("Save")
            assertArrayEquals(original, current())
            assertFalse(store.slots.hasPrevious(sha, engine, slot))
            assertArrayEquals(live, state())
        }

        // Positive control: exactly the same action must replace the selected
        // slot when explicitly confirmed and retain the old bytes separately.
        ui.click("Save")
        ui.requireTitle("Replace Slot 1?")
        ui.click("Confirm")
        ui.awaitEnabled("Save")
        ui.click("Close")
        ui.awaitEnabled("Snapshots & rewind")
        for (other in listOf(StateSlot.Two, StateSlot.Three, StateSlot.Resume)) {
            assertNull(store.slots.read(sha, engine, other))
        }
        val replaced = current()
        assertFalse(original.contentEquals(replaced))
        assertArrayEquals(original, root.resolve("snapshots/$sha/$engine/One.previous").readBytes())
        assertTrue(checkNotNull(session.stepFrame()).frameComplete)
        assertFalse(live.contentEquals(state()))
        session.loadSlot(sha, slot, SaveRepository.sha256Hex(replaced))
        assertArrayEquals(live, state())
    } finally {
        instrumentation.runOnMainSync {
            overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }
        }
        try {
            session.destroy().getOrThrow()
        } finally {
            assertTrue(root.deleteRecursively())
        }
    }
}

/** Read the focused Compose window on the main thread. The dialog uses a
 * non-lazy scroll column, so clipped buttons need no coordinate guesses. */
@TargetApi(29)
private class SnapshotControls(private val activity: MainActivity, private val overlay: ComposeView) {
    fun click(label: String) = await(label, button = true, click = true)
    fun awaitEnabled(label: String) = await(label, button = true)
    fun requireTitle(label: String) = await(label, button = false)

    private fun find(node: SemanticsNode, label: String, button: Boolean): SemanticsNode? {
        val config = node.config
        if (config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true &&
            (!button || (SemanticsProperties.Disabled !in config &&
                config.getOrNull(SemanticsActions.OnClick)?.action != null))) return node
        return node.children.firstNotNullOfOrNull { find(it, label, button) }
    }

    private fun control(label: String, button: Boolean): SemanticsNode? {
        // Never target the underlying library, even if it also has an active game.
        val launcher = label == "Snapshots & rewind"
        val windows = if (launcher) sequenceOf(overlay) else WindowInspector.getGlobalWindowViews()
            .asSequence().filterIsInstance<ViewGroup>().filter { it !== activity.window.decorView }
        val title = if (label == "Save" || label == "Close") "Snapshots & rewind" else "Replace Slot 1?"
        return windows.filter { it.isAttachedToWindow && it.hasWindowFocus() }
            .flatMap { it.descendants }.filterIsInstance<ViewRootForTest>()
            .map { it.semanticsOwner.rootSemanticsNode }
            .filter { launcher || find(it, title, false) != null }
            .firstNotNullOfOrNull { find(it, label, button) }
    }

    private fun await(label: String, button: Boolean, click: Boolean = false) {
        val completed = CompletableFuture<Unit>()
        val frame = object : Runnable {
            override fun run() {
                if (completed.isDone) return
                try {
                    val node = control(label, button)
                    if (node == null) {
                        activity.window.decorView.postOnAnimation(this)
                        return
                    }
                    if (click) check(node.config[SemanticsActions.OnClick].action?.invoke() == true)
                    completed.complete(Unit)
                } catch (failure: Throwable) {
                    completed.completeExceptionally(failure)
                }
            }
        }
        activity.runOnUiThread(frame)
        try {
            completed.get(10, TimeUnit.SECONDS)
        } catch (timeout: java.util.concurrent.TimeoutException) {
            throw AssertionError("No focused snapshot control for $label", timeout)
        } finally {
            completed.cancel(false)
        }
    }
}
