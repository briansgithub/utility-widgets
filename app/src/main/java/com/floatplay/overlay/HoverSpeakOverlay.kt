package com.floatplay.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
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
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Floating Hover Speak bubble: drag over any UI element to highlight it, double-tap to read
 * aloud immediately using the active mode, or tap / press-and-hold to pick a reading mode.
 */
internal class HoverSpeakOverlay(
    private val context: Context,
    private val onHover: (Int, Int) -> Unit,
    private val onHoverEnd: () -> Unit,
    private val onDoubleTap: (Int, Int) -> Unit,
    private val spokes: (Int, Int) -> List<SnippetWheel.Spoke>,
) {
    private val manager = context.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences("speak_overlay", Context.MODE_PRIVATE)
    private val wheel = SnippetWheel(context, manager)
    private var bubble: FrameLayout? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var highlightView: HighlightLayer? = null
    private var progressPill: View? = null
    private var progressText: TextView? = null
    private var clearHighlightTask: Runnable? = null
    private var lastHoverAt = 0L

    private val accent get() = ToolSettings.color(context, OverlayService.WIDGET_SPEAK)
    private val accentText get() = if (Color.luminance(accent) > 0.48f) 0xFF10151C.toInt() else Color.WHITE
    private val screen get() = manager.currentWindowMetrics.bounds
    private val safe get() = Rect(screen).apply {
        val insets = manager.currentWindowMetrics.windowInsets
            .getInsetsIgnoringVisibility(
                android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout(),
            )
        left += insets.left
        right -= insets.right
        top += insets.top
        bottom -= insets.bottom
    }

    fun show() {
        val sizeDp = ToolSettings.size(context, OverlayService.WIDGET_SPEAK)
        val size = dp(sizeDp)
        val existing = bubble
        val existingParams = bubbleParams
        if (existing != null && existingParams != null) {
            existingParams.width = size
            existingParams.height = size
            clamp(existingParams, size)
            styleBubble(existing, size)
            try {
                manager.updateViewLayout(existing, existingParams)
            } catch (_: RuntimeException) {
            }
            return
        }

        val area = safe
        val defaultX = area.right - size - dp(12)
        val defaultY = area.top + area.height() / 2 - size / 2
        val params = overlayParams(
            size,
            size,
            prefs.getInt(KEY_X, defaultX).coerceIn(area.left, (area.right - size).coerceAtLeast(area.left)),
            prefs.getInt(KEY_Y, defaultY).coerceIn(area.top, (area.bottom - size).coerceAtLeast(area.top)),
            touchable = true,
        )

        val icon = ImageView(context).apply {
            setImageResource(R.drawable.ic_speak)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val container = FrameLayout(context).apply {
            contentDescription = context.getString(R.string.speak_bubble_description)
            elevation = dp(4).toFloat()
            outlineProvider = ViewOutlineProvider.BACKGROUND
            alpha = IDLE_ALPHA
            addView(icon, FrameLayout.LayoutParams(size / 2, size / 2, Gravity.CENTER))
        }
        styleBubble(container, size)
        attachTouch(container, params)
        container.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            v.systemGestureExclusionRects = listOf(Rect(0, 0, v.width, v.height))
        }
        try {
            manager.addView(container, params)
            bubble = container
            bubbleParams = params
        } catch (_: RuntimeException) {
        }
    }

    fun bubbleCenter(): Pair<Int, Int>? {
        val view = bubble?.takeIf { it.isAttachedToWindow } ?: return null
        val xy = IntArray(2).also(view::getLocationOnScreen)
        return (xy[0] + view.width / 2) to (xy[1] + view.height / 2)
    }

    fun bubbleBounds(): Rect? {
        val view = bubble?.takeIf { it.isAttachedToWindow } ?: return null
        val xy = IntArray(2).also(view::getLocationOnScreen)
        return Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
    }

    fun highlight(rect: Rect?, label: String? = null, autoClearMs: Long = 0L) {
        clearHighlightTask?.let(handler::removeCallbacks)
        clearHighlightTask = null
        if (rect == null || rect.isEmpty) {
            highlightView?.let { try { manager.removeView(it) } catch (_: RuntimeException) { } }
            highlightView = null
            return
        }
        val layer = highlightView ?: HighlightLayer(context).also {
            try {
                manager.addView(it, overlayParams(-1, -1, 0, 0, touchable = false))
                highlightView = it
            } catch (_: RuntimeException) {
                return
            }
        }
        layer.targetRect = rect
        layer.label = label.orEmpty()
        layer.accentColor = accent
        layer.invalidate()
        if (autoClearMs > 0L) {
            val task = Runnable { highlight(null) }
            clearHighlightTask = task
            handler.postDelayed(task, autoClearMs)
        }
    }

    fun showProgress(message: String, onCancel: () -> Unit) {
        val existingText = progressText
        if (progressPill != null && existingText != null) {
            existingText.text = message
            return
        }
        val label = TextView(context).apply {
            text = message
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(dp(14), dp(10), dp(8), dp(10))
        }
        val cancel = Button(context).apply {
            setText(android.R.string.cancel)
            isAllCaps = false
            textSize = 13f
            minHeight = dp(40)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(0xFF344450.toInt())
                cornerRadius = dp(16).toFloat()
            }
            setOnClickListener { onCancel() }
        }
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(8), dp(4))
            elevation = dp(6).toFloat()
            background = GradientDrawable().apply {
                setColor(0xEE18212A.toInt())
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), 0x666EDAE5)
            }
            addView(label)
            addView(cancel)
        }
        val area = safe
        val params = overlayParams(-2, -2, area.left + dp(16), area.top + dp(12), touchable = true).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
        }
        try {
            manager.addView(pill, params)
            progressPill = pill
            progressText = label
        } catch (_: RuntimeException) {
        }
    }

    fun hideProgress() {
        progressPill?.let { try { manager.removeView(it) } catch (_: RuntimeException) { } }
        progressPill = null
        progressText = null
    }

    fun clear() {
        wheel.dismiss()
        highlight(null)
        hideProgress()
        bubble?.let { try { manager.removeView(it) } catch (_: RuntimeException) { } }
        bubble = null
        bubbleParams = null
    }

    private fun styleBubble(container: FrameLayout, size: Int) {
        val rim = if (Color.luminance(accent) > 0.48f) 0x33000000 else 0x80FFFFFF.toInt()
        container.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(accent)
            setStroke(dp(2).coerceAtLeast(2), rim)
        }
        val icon = container.getChildAt(0) as? ImageView ?: return
        icon.layoutParams = FrameLayout.LayoutParams(size / 2, size / 2, Gravity.CENTER)
        icon.setColorFilter(accentText)
    }

    private fun attachTouch(view: FrameLayout, params: WindowManager.LayoutParams) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragged = false
        var held = false
        var lastTapAt = 0L
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        val doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout().toLong().coerceIn(220L, 380L)

        fun settle(active: Boolean, scale: Float = 1f) {
            view.animate().cancel()
            view.animate()
                .alpha(if (active) 1f else IDLE_ALPHA)
                .scaleX(scale)
                .scaleY(scale)
                .setDuration(if (active) 70 else 180)
                .start()
        }

        fun openWheel(sticky: Boolean) {
            val (cx, cy) = bubbleCenter() ?: return
            wheel.show(PointF(cx.toFloat(), cy.toFloat()), safe, spokes(cx, cy), accent, accentText, sticky)
        }

        val singleTapTask = Runnable {
            openWheel(sticky = true)
        }
        val holdTask = Runnable {
            held = true
            handler.removeCallbacks(singleTapTask)
            lastTapAt = 0L
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            view.animate().scaleX(1.06f).scaleY(1.06f).setDuration(90).start()
            openWheel(sticky = false)
        }

        view.setOnTouchListener { target, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    held = false
                    settle(active = true, scale = 0.94f)
                    handler.postDelayed(holdTask, SnippetWheel.HOLD_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (held) {
                        wheel.track(event.rawX, event.rawY)
                    } else if (dragged || dx * dx + dy * dy > slop * slop) {
                        if (!dragged) {
                            dragged = true
                            lastTapAt = 0L
                            handler.removeCallbacks(holdTask)
                            handler.removeCallbacks(singleTapTask)
                            view.animate().scaleX(1.04f).scaleY(1.04f).setDuration(80).start()
                        }
                        params.x = startX + dx.roundToInt()
                        params.y = startY + dy.roundToInt()
                        clamp(params, params.width)
                        try {
                            manager.updateViewLayout(target, params)
                        } catch (_: RuntimeException) {
                        }
                        val now = event.eventTime
                        if (now - lastHoverAt >= HOVER_THROTTLE_MS) {
                            lastHoverAt = now
                            bubbleCenter()?.let { (cx, cy) -> onHover(cx, cy) }
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(holdTask)
                    settle(active = false, scale = 1f)
                    when {
                        held -> wheel.release(event.rawX, event.rawY)
                        dragged -> {
                            prefs.edit().putInt(KEY_X, params.x).putInt(KEY_Y, params.y).apply()
                            bubbleCenter()?.let { (cx, cy) -> onHover(cx, cy) }
                            onHoverEnd()
                        }
                        else -> {
                            val now = event.eventTime
                            if (lastTapAt > 0L && now - lastTapAt <= doubleTapTimeout) {
                                handler.removeCallbacks(singleTapTask)
                                lastTapAt = 0L
                                target.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                                pulse(target)
                                bubbleCenter()?.let { (cx, cy) -> onDoubleTap(cx, cy) }
                            } else {
                                lastTapAt = now
                                handler.removeCallbacks(singleTapTask)
                                handler.postDelayed(singleTapTask, doubleTapTimeout)
                            }
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(holdTask)
                    settle(active = false, scale = 1f)
                    if (held) wheel.dismiss()
                }
            }
            true
        }
    }

    private fun pulse(view: View) {
        view.animate().scaleX(0.86f).scaleY(0.86f).setDuration(65).withEndAction {
            view.animate().scaleX(1f).scaleY(1f).setDuration(85).start()
        }.start()
    }

    private fun clamp(params: WindowManager.LayoutParams, size: Int) {
        val area = safe
        params.x = params.x.coerceIn(area.left, (area.right - size).coerceAtLeast(area.left))
        params.y = params.y.coerceIn(area.top, (area.bottom - size).coerceAtLeast(area.top))
    }

    private fun overlayParams(width: Int, height: Int, x: Int, y: Int, touchable: Boolean) =
        WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
            setFitInsetsTypes(0)
        }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).roundToInt()

    private class HighlightLayer(context: Context) : View(context) {
        var targetRect: Rect? = null
        var label: String = ""
        var accentColor: Int = 0xFF6EDAE5.toInt()

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f * context.resources.displayMetrics.density
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val radius = 10f * context.resources.displayMetrics.density

        private val origin = IntArray(2)

        override fun onDraw(canvas: Canvas) {
            val rect = targetRect ?: return
            getLocationOnScreen(origin)
            strokePaint.color = 0xEE6EDAE5.toInt()
            fillPaint.color = 0x266EDAE5
            val box = RectF(
                (rect.left - origin[0]).toFloat(),
                (rect.top - origin[1]).toFloat(),
                (rect.right - origin[0]).toFloat(),
                (rect.bottom - origin[1]).toFloat(),
            )
            canvas.drawRoundRect(box, radius, radius, fillPaint)
            canvas.drawRoundRect(box, radius, radius, strokePaint)
        }
    }

    companion object {
        private const val KEY_X = "speak_bubble_x"
        private const val KEY_Y = "speak_bubble_y"
        private const val IDLE_ALPHA = 0.65f
        private const val HOVER_THROTTLE_MS = 60L
    }
}
