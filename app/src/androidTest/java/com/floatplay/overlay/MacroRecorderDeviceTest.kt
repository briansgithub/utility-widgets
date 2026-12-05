package com.floatplay.overlay

import android.app.Instrumentation
import android.app.UiAutomation
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MacroRecorderDeviceTest {
    private val instrumentation: Instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val automation: UiAutomation get() = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

    @Test fun reloadsAppRecordingsAndGestureAnchorsFromStorage() {
        val context = instrumentation.targetContext
        val directory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "macro-store").toFile()
        try {
            val isolated = object : ContextWrapper(context) {
                override fun getNoBackupFilesDir() = directory
            }
            val selector = MacroSelector("fixture:id/item", "Button", parentId = "fixture:id/list")
            val stroke = MacroStroke(listOf(MacroPoint(0.25f, 0.5f), MacroPoint(0.75f, 0.5f)), 300L)
            val steps = listOf(MacroStep(MacroAction.GESTURE, selector, insideItem = true, stroke = stroke, useItem = true))
            val native = MacroRecording(MacroScope("fixture"), steps, selector, selector, itemDepth = 2)
            val web = native.copy(scope = MacroScope("com.android.chrome", "https://example.com", browser = true))
            val presets = listOf(MacroPreset(name = "Fixture", recordings = listOf(native, web)))
            MacroStore(isolated).save(presets)
            assertEquals(presets, MacroStore(isolated).load())
            val snippets = listOf(MacroSnippet("Steps", "First line\nSecond line"))
            MacroStore(isolated).saveSnippets(snippets)
            assertEquals(snippets, MacroStore(isolated).loadSnippets())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun recordsAndReplaysMenuAfterItsAnchorMoves() {
        withFixture {
            click("Open Macros")
            click("Record")
            click("Current screen")
            find("Perform the actions in the app.")
            click("Thread actions")
            find("● Recording · 1 step")
            val archive = bounds(find("Archive"))
            click("Teach tap")
            val pointer = bounds(find("Run or select the highlighted target"))
            val offset = 18 * instrumentation.targetContext.resources.displayMetrics.density
            drag(pointer.exactCenterX(), pointer.exactCenterY(), archive.exactCenterX(),
                archive.exactCenterY() + pointer.height() / 2f + offset)
            click("Run or select the highlighted target")
            find("Archives: 1")
            find("● Recording · 2 steps")
            click("Stop")
            find("Recorded actions")
            click("Done")
            click("Move menu")
            click("Play")
            find("Archives: 2")
            find("Macro complete.")
            click("Options")
            click("Step through")
            find("Step 1 of 2")
            activate("Next")
            find("Step 2 of 2")
            find("Archive")
            activate("Next")
            find("Archives: 3")
        }
    }

    @Test fun insertsSnippetIntoTheExistingPrompt() {
        withFixture {
            click("Prompt field")
            click("Open Macros")
            click("Snippets")
            click("Insert Phased plan")
            find("Draft Please develop the plan in a phased approach. When the plan is ready, we will proceed with phase 1")
            click("Manage snippets")
            click("Add snippet")
            setText("Snippet name", "Fixture snippet")
            setText("Text to insert", "First line\nSecond line")
            activate("Save")
            find("Insert Fixture snippet")
            click("Manage snippets")
            clickChoice("Fixture snippet")
            setText("Fixture snippet", "Edited snippet")
            activate("Save")
            find("Insert Edited snippet")
            click("Manage snippets")
            clickChoice("Edited snippet")
            activate("Delete")
            clickChoice("Delete snippet")
            find("Insert Phased plan")
            val store = MacroStore(instrumentation.targetContext)
            val deadline = SystemClock.uptimeMillis() + 3_000L
            while (store.loadSnippets().any { it.name == "Edited snippet" } && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(80)
            }
            assertTrue(store.loadSnippets().none { it.name == "Edited snippet" })
        }
    }

    @Test fun archivesOnlyTheReviewedRowsAcrossScrollPages() {
        withFixture(showThreadList = true) {
            click("Open Macros")
            click("Record")
            clickChoice("Item I point at")
            aimAt("Thread 02")
            find("Perform the actions in the app.")
            click("Teach tap")
            aimAt("Thread 02")
            find("Archives: 1")
            find("● Recording · 1 step")
            activate("Stop")
            activate("Done")
            activate("Options")
            clickChoice("Mark items")
            activate("Mark Thread 01")
            activate("Mark Thread 03")
            find("Review (2)")
            scrollToBottom()
            activate("Mark Thread 40")
            activate("Review (3)")
            clickChoice("Remove · Thread 03")
            clickChoice("Run 2 marked")
            find("2 of 2 verified. Batch complete.", timeoutMs = 18_000L)
            find("Thread 02, Thread 01, Thread 40")
        }
    }

    private fun aimAt(label: String) {
        val target = bounds(find(label))
        val handle = "Run or select the highlighted target"
        val pointer = bounds(find(handle))
        val offset = 18 * instrumentation.targetContext.resources.displayMetrics.density
        drag(pointer.exactCenterX(), pointer.exactCenterY(), target.exactCenterX(),
            target.exactCenterY() + pointer.height() / 2f + offset)
        click(handle)
    }

    private fun scrollToBottom() {
        repeat(8) {
            if (!find("Fixture threads").performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return
            SystemClock.sleep(450L)
        }
        throw AssertionError("The fixture did not reach the last page.")
    }

    private fun withFixture(showThreadList: Boolean = false, run: () -> Unit) {
        val context = instrumentation.targetContext
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        if (InstrumentationRegistry.getArguments().getString("freshMacroEmulator") == "true") {
            check(Build.HARDWARE in setOf("ranchu", "goldfish"))
            shell("settings delete secure enabled_accessibility_services")
            // Give AccessibilityManager time to clear the disconnected service from the previous run.
            SystemClock.sleep(500L)
            shell("settings put secure enabled_accessibility_services com.floatplay.overlay/com.floatplay.overlay.MacroAccessibilityService")
            shell("settings put secure accessibility_enabled 1")
        }
        val prefs = ToolSettings.prefs(context)
        val original = prefs.getBoolean(OverlayService.KEY_MACROS_ENABLED, false)
        context.startActivity(Intent().setComponent(ComponentName(instrumentation.context.packageName,
            MacroFixtureActivity::class.java.name))
            .putExtra("showThreadList", showThreadList)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        try {
            find("Archives: 0")
            val ready = SystemClock.uptimeMillis() + 8_000L
            while (!MacroAccessibilityService.accessibilityEnabled(context) && SystemClock.uptimeMillis() < ready) {
                SystemClock.sleep(100L)
            }
            assertTrue("Macro accessibility service did not bind", MacroAccessibilityService.accessibilityEnabled(context))
            prefs.edit().putBoolean(OverlayService.KEY_MACROS_ENABLED, true).apply()
            run()
        } finally {
            prefs.edit().putBoolean(OverlayService.KEY_MACROS_ENABLED, original).apply()
        }
    }

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
    }

    private fun setText(label: String, value: String) {
        val arguments = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        assertTrue(find(label, editable = true).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments))
    }

    private fun click(label: String) {
        val bounds = bounds(find(label))
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            input(time, action, bounds.exactCenterX(), bounds.exactCenterY())
        }
    }

    private fun clickChoice(label: String) {
        val item = find(label, inList = true)
        assertTrue(item.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun activate(label: String) {
        assertTrue(find(label).performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun drag(x: Float, y: Float, endX: Float, endY: Float) {
        val time = SystemClock.uptimeMillis()
        input(time, MotionEvent.ACTION_DOWN, x, y)
        for (step in 1..8) {
            SystemClock.sleep(25)
            input(time, MotionEvent.ACTION_MOVE, x + (endX - x) * step / 8, y + (endY - y) * step / 8)
        }
        input(time, MotionEvent.ACTION_UP, endX, endY)
    }

    private fun input(time: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, x, y, 0)
        event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        automation.injectInputEvent(event, true)
        event.recycle()
    }

    private fun bounds(node: AccessibilityNodeInfo) = android.graphics.Rect().also(node::getBoundsInScreen)

    private fun find(label: String, editable: Boolean = false, inList: Boolean = false, timeoutMs: Long = 6_000L): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        val seen = linkedSetOf<String>()
        do {
            for (window in automation.windows) {
                val root = window.root ?: continue
                if (root.packageName?.toString() !in setOf(instrumentation.context.packageName, instrumentation.targetContext.packageName)) continue
                val remaining = ArrayDeque(listOf(root))
                while (remaining.isNotEmpty()) {
                    val node = remaining.removeFirst()
                    if (node.isVisibleToUser) {
                        listOfNotNull(node.text, node.contentDescription, node.hintText).forEach {
                            if (it.toString() == label && (!editable || node.isEditable) &&
                                (!inList || generateSequence(node.parent) { parent -> parent.parent }
                                    .any { parent -> parent.className?.toString() == "android.widget.ListView" })) return node
                            seen.add(it.toString())
                        }
                    }
                    repeat(node.childCount) { index -> node.getChild(index)?.let(remaining::add) }
                }
            }
            SystemClock.sleep(80)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Missing $label. Visible on fixture: $seen")
    }
}
