package com.floatplay.overlay

import android.app.Instrumentation
import android.app.UiAutomation
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ContextWrapper
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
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
        recordAndReplayMenu(nonFocusableMenu = false)
    }

    @Test fun recordsAndReplaysNonFocusablePopup() {
        recordAndReplayMenu(nonFocusableMenu = true)
    }

    private fun recordAndReplayMenu(nonFocusableMenu: Boolean) {
        withFixture(nonFocusableMenu = nonFocusableMenu) {
            click("Open Macros")
            click("Record")
            click("Current screen")
            find("Perform the actions in the app.")
            activate("Thread actions")
            val menuItem = find("Archive")
            if (nonFocusableMenu) {
                val popup = automation.windows.single { it.id == menuItem.windowId }
                assertTrue(!popup.isActive && !popup.isFocused)
            }
            find("● Recording · 1 step")
            val archive = bounds(menuItem)
            activate("Teach tap")
            movePointer(archive)
            // Some Android builds close a popup when the pointer is dragged from outside it.
            if (visible("Archive", inFixture = true) == null) activate("Thread actions")
            find("Archive", overlayOnly = true)
            activate(AIM_HANDLE)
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
        withFixture(macros = false, snippets = true) {
            find("Open Snippets", overlayOnly = true)
            assertEquals(null, visible("Open Macros", overlayOnly = true))
            click("Prompt field")
            if (!find("Prompt field", editable = true).isFocused) activate("Prompt field")
            click("Open Snippets")
            find("Prompt field", editable = true, focused = true)
            activate("Insert Phased plan")
            find("Draft Please develop the plan in a phased approach. When the plan is ready, we will proceed with phase 1")
        }
    }

    @Test fun managesLabeledSnippetsInTheAppAndInsertsByLabel() {
        withFixture(macros = false, snippets = false) {
            val context = instrumentation.targetContext
            val prefs = ToolSettings.prefs(context)
            val store = MacroStore(context)
            val label = "Outline"
            val text = "First line\nSecond line"
            shell("am start -W -n ${context.packageName}/.MainActivity")
            scrollToSnippetSettings()
            activate("Manage snippets")
            find("Phased plan", inList = true)
            activate("Add snippet")
            setText("Short label", label)
            setText("Text to insert", text)
            activate("Save")
            find(label, inList = true)
            assertTrue(MacroSnippet(label, text) in store.loadSnippets())

            activate("Done")
            find("Float Tools")
            assertTrue(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
            find("Prompt field")
            prefs.edit().putBoolean(OverlayService.KEY_SNIPPETS_ENABLED, true).apply()
            click("Prompt field")
            if (!find("Prompt field", editable = true).isFocused) activate("Prompt field")
            activate("Open Snippets")
            find(label, overlayOnly = true)
            assertEquals(null, visible(text, overlayOnly = true))
            activate("Insert $label")
            find("Draft $text")
            waitForHidden("Insert $label")

            activate("Open Snippets")
            activate("Manage snippets")
            find(label, inList = true)
            click(label)
            find("Edit snippet")
            setText("Short label", "Edited outline")
            setText("Text to insert", "New outline body")
            activate("Save")
            find("Edited outline", inList = true)
            activate("Done")
            find("Prompt field")
            activate("Open Snippets")
            find("Insert Edited outline", overlayOnly = true)
            assertEquals(null, visible("Insert $label", overlayOnly = true))

            activate("Manage snippets")
            find("Edited outline", inList = true)
            click("Edited outline")
            activate("Remove")
            find("Remove “Edited outline”?")
            activate("Remove")
            waitForHidden("Edited outline")
            activate("Done")
            find("Prompt field")
            activate("Open Snippets")
            find("Insert Phased plan")
            assertEquals(null, visible("Insert Edited outline", overlayOnly = true))
            assertTrue(store.loadSnippets().none { it.name in listOf(label, "Edited outline") })
        }
    }

    @Test fun holdAndSlideToASpokeInsertsIt() {
        withFixture(macros = false, snippets = true) {
            click("Prompt field")
            if (!find("Prompt field", editable = true).isFocused) activate("Prompt field")
            val bubble = bounds(find("Open Snippets", overlayOnly = true))
            val x = bubble.exactCenterX()
            val y = bubble.exactCenterY()
            assertEquals(null, visible("Insert Phased plan", overlayOnly = true))
            val time = SystemClock.uptimeMillis()
            input(time, MotionEvent.ACTION_DOWN, x, y)
            var upX = x
            var upY = y
            try {
                SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 250L)
                val spoke = bounds(find("Insert Phased plan", overlayOnly = true))
                for (step in 1..8) {
                    SystemClock.sleep(25)
                    upX = x + (spoke.exactCenterX() - x) * step / 8
                    upY = y + (spoke.exactCenterY() - y) * step / 8
                    input(time, MotionEvent.ACTION_MOVE, upX, upY)
                }
            } finally {
                input(time, MotionEvent.ACTION_UP, upX, upY)
            }
            find("Draft Please develop the plan in a phased approach. When the plan is ready, we will proceed with phase 1")
            waitForHidden("Insert Phased plan")
        }
    }

    @Test fun draggingTheSnippetsBubbleMovesItWithoutOpeningSpokes() {
        withFixture(macros = false, snippets = true) {
            val width = instrumentation.targetContext.resources.displayMetrics.widthPixels
            val start = bounds(find("Open Snippets", overlayOnly = true))
            val targetX = width * 0.5f
            drag(start.exactCenterX(), start.exactCenterY(), targetX, start.exactCenterY() + 120f)
            awaitBubble { kotlin.math.abs(it.exactCenterX() - targetX) < width * 0.15f }
            assertEquals(null, visible("Insert Phased plan", overlayOnly = true))
            val moved = bounds(find("Open Snippets", overlayOnly = true))
            drag(moved.exactCenterX(), moved.exactCenterY(), width * 0.3f, moved.exactCenterY() - 120f)
            awaitBubble { kotlin.math.abs(it.exactCenterX() - width * 0.3f) < width * 0.15f }
            assertEquals(null, visible("Insert Phased plan", overlayOnly = true))
        }
    }

    private fun awaitBubble(condition: (android.graphics.Rect) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 3_000L
        var last = bounds(find("Open Snippets", overlayOnly = true))
        while (!condition(last) && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(80)
            last = bounds(find("Open Snippets", overlayOnly = true))
        }
        assertTrue("Snippets bubble did not snap to the edge: $last", condition(last))
    }

    private fun scrollToSnippetSettings() {
        find("Float Tools", overlayOnly = true)
        repeat(8) {
            if (visible("Manage snippets") != null) return
            val settings = fixtureNodes().firstOrNull { it.className?.toString() == "android.widget.ScrollView" }
                ?: throw AssertionError("No Float Tools settings list. Visible: " +
                    fixtureNodes().flatMap(::labels).map(CharSequence::toString).toSet())
            assertTrue(settings.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
            SystemClock.sleep(300L)
        }
        find("Manage snippets")
    }

    @Test fun showsAndHidesTheFloatingToolsIndependently() {
        withFixture(snippets = true) {
            val prefs = ToolSettings.prefs(instrumentation.targetContext)
            find("Open Macros", overlayOnly = true)
            find("Open Snippets", overlayOnly = true)
            activate("Open Macros")
            find("Record", overlayOnly = true)
            assertEquals(null, visible("Snippets", overlayOnly = true))
            activate("Open Snippets")
            find("Insert Phased plan", overlayOnly = true)
            prefs.edit().putBoolean(OverlayService.KEY_MACROS_ENABLED, false).apply()
            waitForHidden("Record")
            find("Insert Phased plan", overlayOnly = true)

            prefs.edit().putBoolean(OverlayService.KEY_MACROS_ENABLED, true).apply()
            find("Open Macros", overlayOnly = true)
            prefs.edit().putBoolean(OverlayService.KEY_SNIPPETS_ENABLED, false).apply()
            waitForHidden("Insert Phased plan")
            find("Open Macros", overlayOnly = true)
        }
    }

    private fun waitForHidden(label: String) {
        val deadline = SystemClock.uptimeMillis() + 5_000L
        while (visible(label, overlayOnly = true) != null && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(80L)
        }
        assertEquals(null, visible(label, overlayOnly = true))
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
        movePointer(bounds(find(label)))
        find(label, overlayOnly = true)
        activate(AIM_HANDLE)
    }

    private fun movePointer(target: android.graphics.Rect) {
        val pointer = bounds(find(AIM_HANDLE))
        val offset = 18 * instrumentation.targetContext.resources.displayMetrics.density
        drag(pointer.exactCenterX(), pointer.exactCenterY(), target.exactCenterX(),
            target.exactCenterY() + pointer.height() / 2f + offset)
    }

    private fun scrollToBottom() {
        repeat(8) {
            if (!find("Fixture threads").performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return
            SystemClock.sleep(450L)
        }
        throw AssertionError("The fixture did not reach the last page.")
    }

    private fun withFixture(
        showThreadList: Boolean = false,
        nonFocusableMenu: Boolean = false,
        macros: Boolean = true,
        snippets: Boolean = false,
        run: () -> Unit,
    ) {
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
        val originalMacros = prefs.getBoolean(OverlayService.KEY_MACROS_ENABLED, false)
        val originalSnippets = prefs.getBoolean(OverlayService.KEY_SNIPPETS_ENABLED, false)
        try {
            instrumentation.runOnMainSync {
                prefs.edit().putBoolean(OverlayService.KEY_MACROS_ENABLED, false)
                    .putBoolean(OverlayService.KEY_SNIPPETS_ENABLED, false).apply()
            }
            val fixture = "${instrumentation.context.packageName}/${MacroFixtureActivity::class.java.name}"
            shell("am start -W -n $fixture -f 0x10008000 --ez showThreadList $showThreadList " +
                "--ez nonFocusableMenu $nonFocusableMenu")
            find("Archives: 0")
            val ready = SystemClock.uptimeMillis() + 8_000L
            while (!MacroAccessibilityService.accessibilityEnabled(context) && SystemClock.uptimeMillis() < ready) {
                SystemClock.sleep(100L)
            }
            assertTrue("Macro accessibility service did not bind", MacroAccessibilityService.accessibilityEnabled(context))
            prefs.edit().putBoolean(OverlayService.KEY_MACROS_ENABLED, macros)
                .putBoolean(OverlayService.KEY_SNIPPETS_ENABLED, snippets).apply()
            run()
        } finally {
            prefs.edit().putBoolean(OverlayService.KEY_MACROS_ENABLED, originalMacros)
                .putBoolean(OverlayService.KEY_SNIPPETS_ENABLED, originalSnippets).apply()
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

    private fun find(label: String, editable: Boolean = false, inList: Boolean = false,
                     timeoutMs: Long = 6_000L, overlayOnly: Boolean = false, focused: Boolean = false): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        do {
            visible(label, editable, inList, overlayOnly, focused = focused)?.let { return it }
            SystemClock.sleep(80)
        } while (SystemClock.uptimeMillis() < deadline)
        val labels = fixtureNodes().flatMap(::labels).map(CharSequence::toString).toSet()
        throw AssertionError("Missing $label. Visible on fixture: $labels")
    }

    private fun visible(label: String, editable: Boolean = false, inList: Boolean = false,
                        overlayOnly: Boolean = false, inFixture: Boolean = false, focused: Boolean = false): AccessibilityNodeInfo? =
        fixtureNodes().firstOrNull { node ->
            (!overlayOnly || node.packageName?.toString() == instrumentation.targetContext.packageName) &&
                (!inFixture || node.packageName?.toString() == instrumentation.context.packageName) &&
                (!editable || node.isEditable) && (!focused || node.isFocused) &&
                // Buttons default to all caps, so the exposed text can be "MANAGE SNIPPETS".
                labels(node).any { it.toString().equals(label, ignoreCase = true) } &&
                (!inList || generateSequence(node.parent) { it.parent }
                    .any { it.className?.toString() == "android.widget.ListView" })
        }

    private fun fixtureNodes(): Sequence<AccessibilityNodeInfo> = sequence {
        val packages = setOf(instrumentation.context.packageName, instrumentation.targetContext.packageName)
        for (window in automation.windows) {
            val root = window.root ?: continue
            if (root.packageName?.toString() !in packages) continue
            val remaining = ArrayDeque(listOf(root))
            while (remaining.isNotEmpty()) {
                val node = remaining.removeFirst()
                if (node.isVisibleToUser) yield(node)
                repeat(node.childCount) { index -> node.getChild(index)?.let(remaining::add) }
            }
        }
    }

    private fun labels(node: AccessibilityNodeInfo) = listOfNotNull(node.text, node.contentDescription, node.hintText)

    companion object {
        private const val AIM_HANDLE = "Run or select the highlighted target"
    }
}
