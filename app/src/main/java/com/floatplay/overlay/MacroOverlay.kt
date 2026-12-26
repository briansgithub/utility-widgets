package com.floatplay.overlay

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

internal class MacroOverlay(
    private val context: Context,
    private val tool: String,
    private val onDockChanged: () -> Unit = {},
) {
    private val manager = context.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val isSnippets = tool == OverlayService.WIDGET_SNIPPETS
    private val defaultPosition get() = if (isSnippets) OverlayDefaults.SNIPPETS else OverlayDefaults.MACROS
    private val prefs = context.getSharedPreferences(if (isSnippets) "snippets_overlay" else "macro_overlay", Context.MODE_PRIVATE)
    private var dock: View? = null
    private var dockParams: WindowManager.LayoutParams? = null
    private var pointer: Button? = null
    private var outline: Outline? = null
    private var dialog: AlertDialog? = null
    private var capture: View? = null
    private val markers = mutableListOf<View>()
    private var pendingChoice: Runnable? = null
    private val wheel = SnippetWheel(context, manager)
    private val accent get() = ToolSettings.color(context, tool)
    private val accentText get() = if (Color.luminance(accent) > 0.48f) 0xFF10151C.toInt() else Color.WHITE
    private val screen get() = manager.currentWindowMetrics.bounds
    private val safe get() = OverlayWindowHelper.safeArea(manager).toRect()

    fun bubble(open: () -> Unit, hideAll: () -> Unit) {
        val size = dp(ToolSettings.size(context, tool))
        val params = dockParams(size, size)
        val button = Button(context).apply {
            text = if (isSnippets) "Aa" else "●▶"
            contentDescription = context.getString(if (isSnippets) R.string.macro_service_open_snippets else R.string.macro_service_open_macros)
            textSize = 17f
            isAllCaps = false
            setTextColor(accentText)
            setPadding(0, 0, 0, 0)
            background = background(accent, size.toFloat() / 2)
            setOnClickListener { open() }
            setOnLongClickListener { hideAll(); true }
        }
        drag(button, button, params, longClick = true, moved = { saveDock(params, button) })
        excludeEdgeGestures(button)
        showDock(button, params)
    }

    /**
     * Minimal Snippets bubble: drag to move anywhere on screen, hold and slide to a
     * spoke to insert it, or tap to show the spokes and tap one.
     */
    fun snippetBubble(spokes: () -> List<SnippetWheel.Spoke>) {
        val sizeDp = ToolSettings.size(context, tool)
        val size = dp(sizeDp)
        val params = dockParams(size, size)
        val button = Button(context).apply {
            text = "Aa"
            contentDescription = context.getString(R.string.macro_service_open_snippets)
            textSize = (sizeDp * 0.32f).coerceIn(13f, 20f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = -0.02f
            includeFontPadding = false
            gravity = Gravity.CENTER
            isAllCaps = false
            setTextColor(accentText)
            setPadding(0, 0, 0, 0)
            stateListAnimator = null
            elevation = dp(4).toFloat()
            outlineProvider = ViewOutlineProvider.BACKGROUND
            background = bubbleBackground(accent, size.toFloat() / 2)
            alpha = IDLE_ALPHA
        }
        fun settle(active: Boolean, scale: Float = 1f) {
            button.animate().cancel()
            button.animate()
                .alpha(if (active) 1f else IDLE_ALPHA)
                .scaleX(scale)
                .scaleY(scale)
                .setDuration(if (active) 80 else 180)
                .start()
        }
        fun center(): PointF {
            val xy = IntArray(2).also(button::getLocationOnScreen)
            return PointF(xy[0] + button.width / 2f, xy[1] + button.height / 2f)
        }
        fun open(sticky: Boolean) = wheel.show(center(), safe, spokes(), accent, accentText, sticky)
        button.setOnClickListener { open(sticky = true) }
        button.setOnLongClickListener { open(sticky = true); true }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragged = false
        var held = false
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        val hold = Runnable {
            held = true
            button.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            button.animate().scaleX(1.06f).scaleY(1.06f).setDuration(100).start()
            open(sticky = false)
        }
        button.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    held = false
                    settle(active = true, scale = 0.94f)
                    view.postDelayed(hold, SnippetWheel.HOLD_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (held) wheel.track(event.rawX, event.rawY)
                    else if (dragged || dx * dx + dy * dy > slop * slop) {
                        if (!dragged) button.animate().scaleX(1.04f).scaleY(1.04f).setDuration(80).start()
                        dragged = true
                        view.removeCallbacks(hold)
                        params.x = startX + dx.roundToInt()
                        params.y = startY + dy.roundToInt()
                        clamp(params, view)
                        manager.updateViewLayout(view, params)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    view.removeCallbacks(hold)
                    settle(active = false, scale = 1f)
                    when {
                        held -> wheel.release(event.rawX, event.rawY)
                        dragged -> saveDock(params, view)
                        else -> view.performClick()
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(hold)
                    settle(active = false, scale = 1f)
                    if (held) wheel.dismiss()
                }
            }
            true
        }
        excludeEdgeGestures(button)
        showDock(button, params)
    }

    // An edge-docked bubble sits in the system back-gesture zone; without this, dragging or
    // holding and sliding inward from it triggers Back and cancels the touch.
    private fun excludeEdgeGestures(view: View) {
        view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            v.systemGestureExclusionRects = listOf(Rect(0, 0, v.width, v.height))
        }
    }

    fun panel(
        title: String,
        description: String?,
        actions: List<Control>,
        rows: List<Control> = emptyList(),
        close: (() -> Unit)? = null,
    ) {
        val width = minOf(dp(320), safe.width())
        val host = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(8))
            background = background(0xFF202B35.toInt(), dp(16).toFloat())
            elevation = dp(6).toFloat()
        }
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val label = TextView(context).apply {
            text = title
            textSize = 15f
            setTextColor(Color.WHITE)
            maxLines = 2
            minHeight = dp(40)
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
        if (close != null) {
            val description = context.getString(if (isSnippets) R.string.macro_service_close_snippets else R.string.macro_service_close_macros)
            header.addView(button(Control("×", description, run = close)), LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        host.addView(header)
        if (!description.isNullOrBlank()) host.addView(TextView(context).apply {
            text = description
            textSize = 13f
            maxLines = 3
            setTextColor(0xFFC8D4E0.toInt())
            setPadding(0, 0, 0, dp(6))
        })
        if (rows.isNotEmpty()) {
            val entries = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                rows.forEach { control ->
                    addView(button(control).apply {
                        gravity = Gravity.CENTER_VERTICAL or Gravity.START
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(dp(12), 0, dp(12), 0)
                    }, LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(4) })
                }
            }
            host.addView(ScrollView(context).apply { addView(entries) }, LinearLayout.LayoutParams(-1,
                minOf(dp(52) * rows.size, dp(230), (safe.height() / 3).coerceAtLeast(dp(48)))))
        }
        actions.chunked(4).forEach { group ->
            host.addView(LinearLayout(context).apply {
                group.forEach { control ->
                    addView(button(control), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
                }
            })
        }
        val params = dockParams(width, -2)
        drag(label, host, params, moved = { saveDock(params, host) })
        showDock(host, params)
    }

    fun showPointer(title: String, confirm: () -> Unit, moved: () -> Unit) {
        if (pointer != null) return
        val size = dp(56)
        val area = safe
        val params = params(size, size, area.centerX() - size / 2, area.top + area.height() * 2 / 3, touchable = true)
        val handle = Button(context).apply {
            text = "◎"
            contentDescription = title
            textSize = 21f
            setTextColor(accentText)
            setPadding(0, 0, 0, 0)
            background = background(accent, size.toFloat() / 2)
            setOnClickListener { confirm() }
        }
        pointer = handle
        var previousBounds: Rect? = null
        handle.viewTreeObserver.addOnPreDrawListener {
            val currentBounds = bounds(handle)
            if (currentBounds != previousBounds) {
                previousBounds = currentBounds
                handle.post { if (pointer === handle) moved() }
            }
            true
        }
        drag(handle, handle, params)
        manager.addView(handle, params)
    }

    fun pointerPoint(): Pair<Int, Int>? {
        val handle = pointer?.takeIf { it.isAttachedToWindow && it.isLaidOut } ?: return null
        val location = bounds(handle)
        val above = location.top - dp(18)
        val y = if (above < safe.top) location.bottom + dp(18) else above
        return location.centerX() to y
    }

    fun setPointerEnabled(enabled: Boolean) {
        pointer?.isEnabled = enabled
    }

    fun removePointer() {
        pointer?.let(manager::removeView)
        pointer = null
    }

    fun highlight(bounds: Rect? = null, point: Pair<Int, Int>? = null) {
        if (bounds == null && point == null) {
            outline?.let(manager::removeView)
            outline = null
            return
        }
        val view = outline ?: Outline(context).also {
            manager.addView(it, params(-1, -1, 0, 0, touchable = false))
            outline = it
        }
        view.bounds = bounds
        view.point = point
        view.invalidate()
    }

    fun markRows(rows: List<Mark>) {
        clearMarkers()
        for (row in rows) {
            val visible = Rect(row.bounds)
            if (!visible.intersect(safe) || visible.height() < dp(30)) continue
            val width = dp(48).coerceAtMost(visible.width())
            val height = dp(48).coerceAtMost(visible.height())
            val x = visible.right - width
            val y = visible.centerY() - height / 2
            val marker = button(Control(if (row.checked) "✓" else "☐", row.description, primary = row.checked) { })
            marker.setOnClickListener { clicked ->
                val location = bounds(clicked)
                row.toggle(location.centerX(), location.centerY())
            }
            markers.add(marker)
            manager.addView(marker, params(width, height, x, y, true))
        }
    }

    fun clearMarkers() {
        markers.forEach(manager::removeView)
        markers.clear()
    }

    fun choose(title: String, choices: List<String>, choose: (Int) -> Unit) {
        showDialog(AlertDialog.Builder(context).setTitle(title)
            .setItems(choices.toTypedArray()) { window, index ->
                window.dismiss()
                pendingChoice?.let(handler::removeCallbacks)
                val next = Runnable { pendingChoice = null; choose(index) }
                pendingChoice = next
                handler.postDelayed(next, 140L)
            }
            .setNegativeButton("Cancel", null).create())
    }

    fun name(default: String = "", save: (String) -> Unit) {
        val field = EditText(context).apply {
            isSingleLine = true
            hint = "Preset name"
            setText(default)
            setSelection(length())
        }
        val holder = LinearLayout(context).apply {
            setPadding(dp(24), 0, dp(24), 0)
            addView(field, LinearLayout.LayoutParams(-1, -2))
        }
        val entry = AlertDialog.Builder(context).setTitle("Save macro").setView(holder)
            .setNegativeButton("Cancel", null).setPositiveButton("Save", null).create()
        showDialog(entry)
        entry.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = field.text.toString().trim()
            if (value.isEmpty() || value.length > 64) field.error = "Enter 1–64 characters"
            else {
                entry.dismiss()
                save(value)
            }
        }
    }

    fun review(title: String, lines: List<String>, action: String, confirm: () -> Unit) {
        val list = TextView(context).apply {
            text = lines.joinToString("\n\n")
            textSize = 15f
            setPadding(dp(24), dp(12), dp(24), dp(12))
        }
        showDialog(AlertDialog.Builder(context).setTitle(title)
            .setView(ScrollView(context).apply { addView(list) }).setNegativeButton("Back", null)
            .setPositiveButton(action) { window, _ -> window.dismiss(); confirm() }.create())
    }

    fun captureGesture(cancel: () -> Unit, finish: (List<MacroPoint>, Long) -> Unit) {
        val points = mutableListOf<MacroPoint>()
        var down = 0L
        val layer = GestureLayer(context)
        layer.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    down = event.eventTime
                    points.clear()
                    points.add(MacroPoint(event.rawX, event.rawY))
                }
                MotionEvent.ACTION_MOVE -> if (points.size < 180) points.add(MacroPoint(event.rawX, event.rawY))
                MotionEvent.ACTION_UP -> {
                    view.performClick()
                    points.add(MacroPoint(event.rawX, event.rawY))
                    removeCapture()
                    finish(points.toList(), event.eventTime - down)
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                    removeCapture()
                    cancel()
                }
            }
            true
        }
        val area = safe
        val stop = button(Control("Cancel gesture", run = { removeCapture(); cancel() }))
        layer.addView(stop, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
            topMargin = area.top + dp(4)
            marginEnd = maxOf(area.left - screen.left, screen.right - area.right) + dp(4)
        })
        capture = layer
        manager.addView(layer, params(-1, -1, 0, 0, touchable = true))
    }

    fun removeCapture() {
        capture?.let(manager::removeView)
        capture = null
    }

    fun dockBounds(): Rect? {
        return dock?.let(::bounds)
    }

    fun blocksGesture(points: List<MacroPoint>): Boolean {
        val obstacles = listOfNotNull(dockBounds(), pointer?.let(::bounds))
        return obstacles.any { area ->
            points.any { area.contains(it.x.toInt(), it.y.toInt()) } || points.zipWithNext().any { (first, second) ->
                val segment = Rect(
                    minOf(first.x, second.x).toInt(), minOf(first.y, second.y).toInt(),
                    maxOf(first.x, second.x).toInt() + 1, maxOf(first.y, second.y).toInt() + 1,
                )
                Rect.intersects(area, segment)
            }
        }
    }

    private fun bounds(view: View): Rect {
        val xy = IntArray(2).also(view::getLocationOnScreen)
        return Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
    }

    fun clear() {
        wheel.dismiss()
        pendingChoice?.let(handler::removeCallbacks)
        pendingChoice = null
        dialog?.dismiss()
        dialog = null
        removeCapture()
        removePointer()
        highlight()
        clearMarkers()
        dock?.let(manager::removeView)
        dock = null
        dockParams = null
    }

    fun reposition() {
        wheel.dismiss()
        val view = dock ?: return
        val params = dockParams ?: return
        val width = if (view.width > 0) view.width else params.width
        val height = if (view.height > 0) view.height else params.height.coerceAtLeast(dp(48))
        OverlayWindowHelper.place(context, tool, manager, params, width, height, defaultPosition)
        try {
            manager.updateViewLayout(view, params)
        } catch (_: RuntimeException) {
        }
        view.post { if (dock === view) onDockChanged() }
    }

    private fun button(control: Control) = Button(context).apply {
        text = control.label
        contentDescription = control.description
        isAllCaps = false
        textSize = 13f
        minWidth = 0
        minimumWidth = 0
        minHeight = dp(48)
        setPadding(dp(4), dp(4), dp(4), dp(4))
        setTextColor(when {
            !control.enabled -> 0xFFADB7C1.toInt()
            control.primary -> accentText
            else -> Color.WHITE
        })
        background = background(if (control.primary) accent else 0xFF344450.toInt(), dp(8).toFloat())
        isEnabled = control.enabled
        setOnClickListener { control.run() }
    }

    private fun showDialog(entry: AlertDialog) {
        dialog?.dismiss()
        dialog = entry
        entry.window?.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        entry.setOnDismissListener { if (dialog === entry) dialog = null }
        entry.show()
    }

    private fun showDock(view: View, params: WindowManager.LayoutParams) {
        dock?.let(manager::removeView)
        dock = view
        dockParams = params
        manager.addView(view, params)
        view.post {
            if (dock === view) {
                val width = if (view.width > 0) view.width else params.width
                val height = if (view.height > 0) view.height else params.height.coerceAtLeast(dp(48))
                OverlayWindowHelper.place(context, tool, manager, params, width, height, defaultPosition)
                try {
                    manager.updateViewLayout(view, params)
                } catch (_: RuntimeException) {
                }
                view.post { if (dock === view) onDockChanged() }
            }
        }
    }

    private fun dockParams(width: Int, height: Int): WindowManager.LayoutParams {
        val lp = params(width, height, 0, 0, true)
        val estimatedHeight = if (height > 0) height else dp(140)
        val hasLegacy = prefs.contains("center_x") || prefs.contains("y")
        val legacyX = if (hasLegacy) {
            val edge = prefs.getInt("center_x", 0)
            val refCenter = OverlayWindowHelper.bounds(manager).centerX
            if (edge > refCenter) edge - width + dp(24) else edge - dp(24)
        } else 0
        val legacyY = prefs.getInt("y", 0)
        OverlayWindowHelper.place(
            context,
            tool,
            manager,
            lp,
            width,
            estimatedHeight,
            defaultPosition,
            hasLegacy = hasLegacy,
            legacyX = legacyX,
            legacyY = legacyY,
        )
        return lp
    }

    private fun saveDock(params: WindowManager.LayoutParams, view: View) {
        val width = if (view.width > 0) view.width else params.width
        val height = if (view.height > 0) view.height else params.height.coerceAtLeast(dp(48))
        OverlayWindowHelper.save(context, tool, manager, params.x, params.y, width, height)
        dock?.post { onDockChanged() }
    }

    private fun params(width: Int, height: Int, x: Int, y: Int, touchable: Boolean) =
        WindowManager.LayoutParams(width, height, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE), PixelFormat.TRANSLUCENT).apply {
            OverlayWindowHelper.configureOverlayParams(this)
            this.x = x
            this.y = y
        }

    private fun clamp(params: WindowManager.LayoutParams, view: View) {
        val width = if (view.width > 0) view.width else params.width
        val height = if (view.height > 0) view.height else params.height.coerceAtLeast(dp(48))
        OverlayWindowHelper.clamp(manager, params, width, height)
    }

    private fun drag(
        handle: View,
        host: View,
        params: WindowManager.LayoutParams,
        longClick: Boolean = false,
        moved: () -> Unit = {},
    ) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragged = false
        var held = false
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        val hold = Runnable { held = true; handle.performLongClick() }
        handle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    held = false
                    if (longClick) handle.postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!held && (dragged || dx * dx + dy * dy > slop * slop)) {
                        dragged = true
                        handle.removeCallbacks(hold)
                        params.x = startX + dx.roundToInt()
                        params.y = startY + dy.roundToInt()
                        clamp(params, host)
                        manager.updateViewLayout(host, params)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    handle.removeCallbacks(hold)
                    if (dragged) moved() else if (!held) view.performClick()
                }
                MotionEvent.ACTION_CANCEL -> handle.removeCallbacks(hold)
            }
            true
        }
    }

    private fun background(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
    }

    private fun bubbleBackground(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
        val rim = if (Color.luminance(color) > 0.48f) 0x33000000 else 0x4DFFFFFF
        setStroke(dp(1).coerceAtLeast(1), rim)
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()

    private class GestureLayer(context: Context) : FrameLayout(context) {
        override fun performClick(): Boolean = super.performClick()
    }

    private class Outline(context: Context) : View(context) {
        var bounds: Rect? = null
        var point: Pair<Int, Int>? = null
        private val outer = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF10282B.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 7f
        }
        private val inner = Paint(outer).apply { color = 0xFF76F3DD.toInt(); strokeWidth = 3f }
        private val location = IntArray(2)
        private val rect = RectF()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            getLocationOnScreen(location)
            bounds?.let {
                rect.set(it)
                rect.offset(-location[0].toFloat(), -location[1].toFloat())
                canvas.drawRoundRect(rect, 6f, 6f, outer)
                canvas.drawRoundRect(rect, 6f, 6f, inner)
            }
            point?.let { (x, y) ->
                canvas.drawCircle((x - location[0]).toFloat(), (y - location[1]).toFloat(), 8f, outer)
                canvas.drawCircle((x - location[0]).toFloat(), (y - location[1]).toFloat(), 8f, inner)
            }
        }
    }

    companion object {
        private const val IDLE_ALPHA = 0.55f
    }

    data class Control(
        val label: String,
        val description: String = label,
        val enabled: Boolean = true,
        val primary: Boolean = false,
        val run: () -> Unit,
    )

    data class Mark(val bounds: Rect, val checked: Boolean, val description: String, val toggle: (Int, Int) -> Unit)
}
