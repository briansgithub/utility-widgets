package com.floatplay.overlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast

/**
 * Orchestrates live hover target previews, multi-page conversation auto-scrolling,
 * enabling Select to Speak, and launching Select to Speak to read aloud.
 */
internal class HoverSpeakController(
    private val service: AccessibilityService,
    private val handler: Handler,
    private val overlay: HoverSpeakOverlay,
    private val activeAppRoot: () -> AccessibilityNodeInfo?,
) {
    private var activeToast: Toast? = null
    private var collecting = false
    private var sessionToken = 0
    private var restoreSelectToSpeakOff = false
    private var popupSeen = false

    fun previewAt(x: Int, y: Int, autoClearMs: Long = 0L) {
        if (collecting) return
        val root = activeAppRoot() ?: return
        val tree = SpeakTree.capture(root)
        val preview = HoverSpeakExtractor.previewAt(tree, x, y)
        overlay.highlight(preview?.bounds?.toRect(), preview?.label, autoClearMs)
    }

    fun trigger(x: Int, y: Int, mode: SpeakMode = ToolSettings.speakMode(service)) {
        cancel()
        overlay.highlight(null)
        val root = activeAppRoot()
        if (root == null) {
            showToast(service.getString(R.string.speak_nothing_found))
            return
        }
        val tree = SpeakTree.capture(root)
        val hit = tree.hitTest(x, y)
        if (hit == null) {
            showToast(service.getString(R.string.speak_nothing_found))
            return
        }

        val engine = ToolSettings.speakEngine(service)
        if (engine == SpeakEngine.ON_SCREEN) {
            val (row, _) = tree.resolveRow(hit)
            val bounds = if (!row.bounds.isEmpty) row.bounds else hit.bounds
            speakOnScreen(bounds.toRect())
            return
        }

        if (mode == SpeakMode.SINGLE_ITEM) {
            val extracted = HoverSpeakExtractor.extractSingle(tree, x, y)
            if (extracted != null) {
                overlay.highlight(extracted.second.toRect(), autoClearMs = 700L)
                speakTextViaPopup(extracted.first)
            } else {
                // No accessible text (e.g., image / canvas): fall back to on-screen Select to Speak (OCR).
                val (row, _) = tree.resolveRow(hit)
                val bounds = if (!row.bounds.isEmpty) row.bounds else hit.bounds
                speakOnScreen(bounds.toRect())
            }
            return
        }

        val (row, list) = tree.resolveRow(hit)
        if (list == null) {
            val extracted = HoverSpeakExtractor.extractSingle(tree, x, y)
            if (extracted != null) speakTextViaPopup(extracted.first)
            else speakOnScreen(hit.bounds.toRect())
            return
        }

        val initialMessages = HoverSpeakExtractor.extractListMessages(tree, list)
        val collector = ConversationCollector(mode)
        val initial = collector.ingestInitial(initialMessages, row.index)
        if (initial.addedCount == 0) {
            val fallback = HoverSpeakExtractor.extractSingle(tree, x, y)
            if (fallback != null) speakTextViaPopup(fallback.first)
            else showToast(service.getString(R.string.speak_nothing_found))
            return
        }
        if (initial.shouldStop) {
            finishCollected(collector)
            return
        }

        val scrollableNode = tree.findScrollableAncestor(row) ?: list
        val scrollBounds = scrollableNode.bounds.toRect()
        val scrollViewId = scrollableNode.viewId
        val scrollClassName = scrollableNode.className
        val token = ++sessionToken
        collecting = true
        overlay.showProgress(service.getString(R.string.speak_collecting, collector.messageCount)) {
            cancel()
            showToast(service.getString(R.string.speak_cancelled))
        }
        scrollAndContinue(token, collector, scrollBounds, scrollViewId, scrollClassName, step = 0)
    }

    fun cancel() {
        sessionToken++
        collecting = false
        overlay.hideProgress()
        overlay.highlight(null)
    }

    /** Called by MacroAccessibilityService when foreground window changes, for optional auto-off. */
    fun onForegroundWindowChanged(packageName: String?) {
        if (!restoreSelectToSpeakOff) return
        if (packageName == SelectToSpeak.DEFAULT_PACKAGE) {
            popupSeen = true
        } else if (popupSeen && packageName != null && packageName != service.packageName) {
            restoreSelectToSpeakOff = false
            popupSeen = false
            if (SelectToSpeak.available(service)) {
                SelectToSpeak.controller(service)?.setActive(false)
            }
        }
    }

    private fun scrollAndContinue(
        token: Int,
        collector: ConversationCollector,
        scrollBounds: Rect,
        scrollViewId: String,
        scrollClassName: String,
        step: Int,
    ) {
        if (!collecting || token != sessionToken) return
        if (step >= MAX_SCROLL_STEPS) {
            finishCollected(collector)
            return
        }

        val scrolled = performScrollForward(scrollBounds, scrollViewId, scrollClassName)
        if (!scrolled) {
            finishCollected(collector)
            return
        }
        handler.postDelayed({
            if (!collecting || token != sessionToken) return@postDelayed
            val root = activeAppRoot()
            if (root == null) {
                finishCollected(collector)
                return@postDelayed
            }
            val tree = SpeakTree.capture(root)
            val list = findMatchingList(tree, scrollBounds, scrollViewId, scrollClassName)
            if (list == null) {
                finishCollected(collector)
                return@postDelayed
            }
            val messages = HoverSpeakExtractor.extractListMessages(tree, list)
            val outcome = collector.ingestScrolledFrame(messages)
            overlay.showProgress(service.getString(R.string.speak_collecting, collector.messageCount)) {
                cancel()
                showToast(service.getString(R.string.speak_cancelled))
            }
            if (outcome.shouldStop || outcome.addedCount == 0) {
                finishCollected(collector)
            } else {
                scrollAndContinue(token, collector, scrollBounds, scrollViewId, scrollClassName, step + 1)
            }
        }, SCROLL_SETTLE_MS)
    }

    private fun finishCollected(collector: ConversationCollector) {
        collecting = false
        overlay.hideProgress()
        val text = collector.buildText()
        if (text.isBlank()) {
            showToast(service.getString(R.string.speak_nothing_found))
        } else {
            speakTextViaPopup(text)
        }
    }

    private fun performScrollForward(scrollBounds: Rect, viewId: String, className: String): Boolean {
        val root = activeAppRoot() ?: return false
        val target = findLiveScrollNode(root, scrollBounds, viewId, className)
        if (target != null) {
            val actionId = when {
                target.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id } ->
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
                target.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD } ->
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else -> null
            }
            if (actionId != null && target.performAction(actionId)) return true
        }
        // Fallback: dispatch a gentle upward swipe inside the scrollable list, avoiding our bubble.
        if (scrollBounds.height() < 160) return false
        val bubbleRect = overlay.bubbleBounds()
        var x = scrollBounds.centerX().toFloat()
        if (bubbleRect != null && bubbleRect.contains(x.toInt(), scrollBounds.centerY())) {
            x = if (scrollBounds.centerX() > scrollBounds.left + scrollBounds.width() / 3) {
                (scrollBounds.left + scrollBounds.width() * 0.25f)
            } else {
                (scrollBounds.left + scrollBounds.width() * 0.75f)
            }
        }
        val startY = (scrollBounds.bottom - scrollBounds.height() * 0.22f).coerceAtLeast(scrollBounds.top + 40f)
        val endY = (scrollBounds.top + scrollBounds.height() * 0.28f).coerceAtLeast(scrollBounds.top + 20f)
        if (startY - endY < 80f) return false
        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 220L))
            .build()
        return service.dispatchGesture(gesture, null, null)
    }

    private fun findLiveScrollNode(
        root: AccessibilityNodeInfo,
        expectedBounds: Rect,
        viewId: String,
        className: String,
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var best: AccessibilityNodeInfo? = null
        var bestScore = -1
        val rect = Rect()
        var visited = 0
        while (queue.isNotEmpty() && visited < 400) {
            val node = queue.removeFirst()
            visited++
            if (node.isScrollable) {
                node.getBoundsInScreen(rect)
                if (Rect.intersects(rect, expectedBounds)) {
                    var score = 1
                    if (viewId.isNotEmpty() && node.viewIdResourceName == viewId) score += 4
                    if (className.isNotEmpty() && node.className?.toString() == className) score += 2
                    if (rect == expectedBounds) score += 3
                    if (score > bestScore) {
                        bestScore = score
                        best = node
                    }
                }
            }
            for (i in 0 until minOf(node.childCount, 40)) {
                node.getChild(i)?.let(queue::add)
            }
        }
        return best
    }

    private fun findMatchingList(
        tree: SpeakTree,
        expectedBounds: Rect,
        viewId: String,
        className: String,
    ): SpeakNode? {
        val expected = SpeakBounds.fromRect(expectedBounds)
        val candidate = tree.nodes
            .filter { it.isListLike && it.bounds.intersects(expected) && it.bounds.height > 120 }
            .maxByOrNull { node ->
                var score = 0
                if (viewId.isNotEmpty() && node.viewId == viewId) score += 4
                if (className.isNotEmpty() && node.className == className) score += 2
                if (node.bounds == expected) score += 3
                score * 1000 + node.children.size
            } ?: return null
        // Match SpeakTree's single-child unwrapping for ScrollView wrappers only.
        if (candidate.isCollection ||
            candidate.className.endsWith("RecyclerView") ||
            candidate.className.endsWith("ListView")
        ) {
            return candidate
        }
        var current = candidate
        repeat(3) {
            val visibleChildren = current.children.map { tree.nodes[it] }.filter { !it.bounds.isEmpty }
            if (visibleChildren.size == 1 && !visibleChildren[0].isCollectionItem && visibleChildren[0].children.size >= 2) {
                current = visibleChildren[0]
            } else {
                return current
            }
        }
        return current
    }

    private fun speakTextViaPopup(text: String) {
        if (!SelectToSpeak.isInstalled(service)) {
            showToast(service.getString(R.string.select_to_speak_not_installed))
            return
        }
        val wasActive = SelectToSpeak.isActive(service)
        if (!wasActive && SelectToSpeak.available(service)) {
            SelectToSpeak.controller(service)?.setActive(true)
            if (ToolSettings.speakAutoTurnOff(service)) {
                restoreSelectToSpeakOff = true
                popupSeen = false
            }
        }

        val safeText = if (text.length > MAX_INTENT_CHARS) text.substring(0, MAX_INTENT_CHARS) else text
        val component = ComponentName(SelectToSpeak.DEFAULT_PACKAGE, POPUP_ACTIVITY_CLASS)
        val processIntent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
            this.component = component
            type = "text/plain"
            putExtra(Intent.EXTRA_PROCESS_TEXT, safeText)
            putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        try {
            service.startActivity(processIntent)
        } catch (_: ActivityNotFoundException) {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                this.component = component
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, safeText)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            try {
                service.startActivity(sendIntent)
            } catch (_: RuntimeException) {
                showToast(service.getString(R.string.speak_launch_failed))
            }
        } catch (_: RuntimeException) {
            showToast(service.getString(R.string.speak_launch_failed))
        }
    }

    /** Fallback / optional mode: enables Select to Speak, taps its floating shortcut, and drags over [target]. */
    private fun speakOnScreen(target: Rect) {
        if (!SelectToSpeak.isInstalled(service)) {
            showToast(service.getString(R.string.select_to_speak_not_installed))
            return
        }
        if (!SelectToSpeak.available(service)) {
            showToast(service.getString(R.string.select_to_speak_access_needed, ExtraDim.GRANT_COMMAND))
            return
        }
        val alreadyActive = SelectToSpeak.isActive(service)
        if (!alreadyActive && SelectToSpeak.controller(service)?.setActive(true) != true) {
            showToast(service.getString(R.string.select_to_speak_failed))
            return
        }
        val token = ++sessionToken
        val initialDelay = if (alreadyActive) 120L else 650L
        waitForSelectToSpeakButtonAndRun(token, target, attempt = 0, delayMs = initialDelay)
    }

    private fun waitForSelectToSpeakButtonAndRun(token: Int, target: Rect, attempt: Int, delayMs: Long) {
        handler.postDelayed({
            if (token != sessionToken) return@postDelayed
            val buttonRect = findSelectToSpeakButtonRect()
            if (buttonRect == null) {
                if (attempt < 6) {
                    waitForSelectToSpeakButtonAndRun(token, target, attempt + 1, 250L)
                } else {
                    showToast(service.getString(R.string.speak_shortcut_ready))
                }
                return@postDelayed
            }
            // Tap the floating Select to Speak accessibility button, then select the target rect.
            val tapPath = Path().apply { moveTo(buttonRect.exactCenterX(), buttonRect.exactCenterY()) }
            val tap = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(tapPath, 0L, 40L))
                .build()
            service.dispatchGesture(tap, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    handler.postDelayed({
                        if (token != sessionToken) return@postDelayed
                        dispatchSelectionOver(target)
                    }, 380L)
                }
            }, handler)
        }, delayMs)
    }

    private fun findSelectToSpeakButtonRect(): Rect? {
        val rect = Rect()
        val bubbleRect = overlay.bubbleBounds()
        for (window in service.windows) {
            if (window.type != AccessibilityWindowInfo.TYPE_SYSTEM &&
                window.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
            ) continue
            val root = window.root
            val pkg = root?.packageName?.toString().orEmpty()
            if (pkg == service.packageName) continue
            window.getBoundsInScreen(rect)
            // The floating accessibility button is a small square-ish system window on the screen edge.
            if (rect.width() in 48..240 && rect.height() in 48..240 &&
                (bubbleRect == null || !Rect.intersects(rect, bubbleRect))
            ) {
                val desc = root?.contentDescription?.toString().orEmpty()
                if (desc.contains("Select to Speak", ignoreCase = true) ||
                    desc.contains("Accessibility", ignoreCase = true) ||
                    pkg == "com.android.systemui"
                ) {
                    return Rect(rect)
                }
            }
        }
        return null
    }

    private fun dispatchSelectionOver(target: Rect) {
        if (target.isEmpty) return
        val path = Path().apply {
            if (target.width() < 120 && target.height() < 120) {
                moveTo(target.exactCenterX(), target.exactCenterY())
            } else {
                val insetX = (target.width() * 0.08f).coerceAtMost(24f)
                val insetY = (target.height() * 0.08f).coerceAtMost(24f)
                moveTo(target.left + insetX, target.top + insetY)
                lineTo(target.right - insetX, target.bottom - insetY)
            }
        }
        val duration = if (target.width() < 120 && target.height() < 120) 40L else 260L
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
            .build()
        service.dispatchGesture(gesture, null, null)
    }

    private fun showToast(message: String) {
        activeToast?.cancel()
        activeToast = Toast.makeText(service, message, Toast.LENGTH_SHORT).also { it.show() }
    }

    companion object {
        const val POPUP_ACTIVITY_CLASS =
            "com.google.android.accessibility.selecttospeak.popup.SelectToSpeakPopupActivity"
        private const val MAX_SCROLL_STEPS = 12
        private const val SCROLL_SETTLE_MS = 340L
        private const val MAX_INTENT_CHARS = 35_000
    }
}
