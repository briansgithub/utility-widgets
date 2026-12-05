package com.floatplay.overlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.SystemClock

internal class MacroBinding(private val start: MacroScreen, private val manualSite: Boolean) {
    fun matches(current: MacroScreen): Boolean =
        current.scope.app == start.scope.app && when {
            start.scope.origin != null -> start.scope.origin == current.scope.origin
            manualSite || start.scope.browser -> start.sameSurface(current) && current.scope.origin == null
            else -> true
        }
}

internal class MacroPlayback(
    private val service: AccessibilityService,
    private val handler: Handler,
    private val screen: () -> MacroScreen?,
    private val show: (Preview) -> Unit,
    private val blocksGesture: (List<MacroPoint>) -> Boolean,
) {
    private var run: Run? = null
    val active get() = run != null

    fun start(
        recording: MacroRecording,
        binding: MacroBinding,
        item: MacroItem?,
        stepThrough: Boolean,
        previewFirst: Boolean,
        done: (String?) -> Unit,
    ) {
        stop()
        run = Run(recording, binding, item, stepThrough, previewFirst, done)
        handler.postDelayed(tick, SETTLE_MS)
    }

    private val tick = Runnable { advance() }

    fun stop() {
        run = null
        handler.removeCallbacks(tick)
    }

    fun onScreenChanged(current: MacroScreen) {
        val currentRun = run ?: return
        if (!currentRun.binding.matches(current)) finish(currentRun, "The app or site changed.")
    }

    fun next() {
        val currentRun = run ?: return
        val preview = currentRun.preview ?: return
        val current = screen()
        if (current == null || !currentRun.binding.matches(current)) {
            finish(currentRun, "The app or site changed.")
            return
        }
        val target = targets(currentRun, current).singleOrNull()
        currentRun.preview = null
        // A semantic action can follow the same control through a menu animation.
        val gestureMoved = currentRun.step.stroke != null && target?.bounds != preview.bounds
        if (target == null || target.info != preview.info || target.selector != preview.selector || gestureMoved) {
            currentRun.deadline = SystemClock.uptimeMillis() + WAIT_MS
            advance()
        } else {
            execute(currentRun, target)
        }
    }

    private fun advance() {
        val currentRun = run ?: return
        if (currentRun.index >= currentRun.recording.steps.size) {
            finish(currentRun, null)
            return
        }
        val current = screen()
        if (current != null && !currentRun.binding.matches(current)) {
            finish(currentRun, "The app or site changed.")
            return
        }
        val candidates = current?.let { targets(currentRun, it) }.orEmpty()
        val target = candidates.singleOrNull()
        if (target == null) {
            if (SystemClock.uptimeMillis() < currentRun.deadline) handler.postDelayed(tick, 90L)
            else {
                val reason = if (candidates.size > 1) "Several controls match." else "The control is unavailable."
                finish(currentRun, "Step ${currentRun.index + 1}: $reason")
            }
            return
        }
        if (currentRun.stepThrough || (currentRun.previewFirst && currentRun.index == 0)) {
            currentRun.preview = target
            show(Preview(currentRun.index, currentRun.recording.steps.size, currentRun.step.summary, target.bounds))
        } else execute(currentRun, target)
    }

    private fun targets(running: Run, current: MacroScreen): List<MacroNode> {
        val item = if (running.step.insideItem) {
            val identity = running.item ?: return emptyList()
            current.rows(identity.shape, depth = running.recording.itemDepth)
                .singleOrNull { identity.matches(it.identity) } ?: return emptyList()
        } else null
        return current.resolve(running.step, item)
    }

    private fun execute(running: Run, target: MacroNode) {
        val step = running.step
        val success: (Boolean) -> Unit = { accepted ->
            if (run === running) {
                if (!accepted) {
                    finish(running, "Step ${running.index + 1}: the app did not accept ${step.action.display.lowercase()}.")
                } else {
                    running.index++
                    running.deadline = SystemClock.uptimeMillis() + WAIT_MS
                    show(Preview(running.index, running.recording.steps.size, "Running…"))
                    handler.postDelayed(tick, SETTLE_MS)
                }
            }
        }
        if (step.stroke != null) {
            if (!gesture(step.stroke, target.bounds, success)) success(false)
        } else {
            val action = target.actionFor(step.action)
            success(action != null && target.info.performAction(action))
        }
    }

    fun gesture(stroke: MacroStroke, bounds: Rect, result: (Boolean) -> Unit): Boolean {
        if (bounds.isEmpty || stroke.points.isEmpty()) return false
        val points = stroke.points.map { point ->
            MacroPoint(bounds.left + point.x * bounds.width(), bounds.top + point.y * bounds.height())
        }
        val display = service.getSystemService(android.view.WindowManager::class.java).currentWindowMetrics.bounds
        if (points.any { !it.x.isFinite() || !it.y.isFinite() || !display.contains(it.x.toInt(), it.y.toInt()) } ||
            blocksGesture(points)) return false
        val path = Path().apply {
            moveTo(points.first().x, points.first().y)
            points.drop(1).forEach { lineTo(it.x, it.y) }
        }
        val description = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, stroke.durationMs.coerceIn(1L, 3_000L))).build()
        return service.dispatchGesture(description, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = result(true)
            override fun onCancelled(gestureDescription: GestureDescription?) = result(false)
        }, handler)
    }

    private fun finish(running: Run, error: String?) {
        stop()
        running.done(error)
    }

    data class Preview(val index: Int, val total: Int, val summary: String, val bounds: Rect? = null)

    private class Run(
        val recording: MacroRecording,
        val binding: MacroBinding,
        val item: MacroItem?,
        val stepThrough: Boolean,
        val previewFirst: Boolean,
        val done: (String?) -> Unit,
    ) {
        var index = 0
        var deadline = SystemClock.uptimeMillis() + WAIT_MS
        var preview: MacroNode? = null
        val step get() = recording.steps[index]
    }

    companion object {
        private const val WAIT_MS = 3_000L
        private const val SETTLE_MS = 230L
    }
}
