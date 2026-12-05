package com.floatplay.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Radial picker that fans snippet labels out from the Snippets bubble like spokes.
 *
 * Hold mode: the finger that opened the wheel stays on the bubble window, so the bubble
 * forwards raw coordinates to [track] and [release]. Sticky mode: the wheel takes taps itself.
 */
internal class SnippetWheel(private val context: Context, private val manager: WindowManager) {
    data class Spoke(val label: String, val description: String, val secondary: Boolean = false, val run: () -> Unit)

    private var layer: Layer? = null
    private var spokes = emptyList<Spoke>()
    private val chips = mutableListOf<TextView>()
    private val chipCenters = mutableListOf<PointF>()
    private var center = PointF()
    private var highlighted = -1
    private var accent = Color.WHITE
    private var accentText = Color.BLACK

    val isOpen get() = layer != null

    fun show(center: PointF, area: Rect, spokes: List<Spoke>, accent: Int, accentText: Int, sticky: Boolean) {
        dismiss()
        if (spokes.isEmpty()) return
        this.center = center
        this.spokes = spokes
        this.accent = accent
        this.accentText = accentText
        highlighted = -1
        val view = Layer(context).apply {
            setBackgroundColor(if (sticky) 0x1F000000 else 0x29000000)
            setOnClickListener { dismiss() }
        }
        spokes.forEachIndexed { index, spoke ->
            val chip = TextView(context).apply {
                text = spoke.label
                contentDescription = spoke.description
                textSize = if (spoke.secondary) 12f else 14f
                maxWidth = dp(168)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                minHeight = dp(40)
                minWidth = dp(56)
                setPadding(dp(14), 0, dp(14), 0)
                alpha = 0f
                isClickable = true
                setOnClickListener { choose(index) }
            }
            chips += chip
            view.addView(chip, FrameLayout.LayoutParams(-2, dp(40)))
        }
        style()
        val params = WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // Touchable in both modes: a hold gesture already in progress stays with the bubble
            // window, and Android leaves untouchable windows out of the accessibility tree.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            setFitInsetsTypes(0)
        }
        layer = view
        manager.addView(view, params)
        view.post { if (layer === view) place(view, area) }
    }

    /** Highlights the spoke nearest the finger once it leaves the bubble's dead zone. */
    fun track(rawX: Float, rawY: Float) {
        val view = layer ?: return
        val next = if (hypot(rawX - center.x, rawY - center.y) < dp(36)) -1
            else chipCenters.indices.minByOrNull { hypot(rawX - chipCenters[it].x, rawY - chipCenters[it].y) } ?: -1
        if (next == highlighted) return
        highlighted = next
        if (next >= 0) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        style()
        view.invalidate()
    }

    fun release(rawX: Float, rawY: Float) {
        track(rawX, rawY)
        if (highlighted >= 0) choose(highlighted) else dismiss()
    }

    fun dismiss() {
        layer?.let(manager::removeView)
        layer = null
        chips.clear()
        chipCenters.clear()
        highlighted = -1
    }

    private fun choose(index: Int) {
        val spoke = spokes.getOrNull(index) ?: return dismiss()
        dismiss()
        spoke.run()
    }

    private fun place(view: Layer, area: Rect) {
        val origin = IntArray(2).also(view::getLocationOnScreen)
        val n = chips.size
        // Fan the spokes toward the middle of the screen; a bubble on an edge gets a half circle.
        val base = atan2(area.exactCenterY() - center.y, area.exactCenterX() - center.x).toDouble()
        val maxSweep = Math.toRadians(if (n > 6) 170.0 else 150.0)
        val spacing = dp(48).toDouble()
        val radius = max(dp(104).toDouble(), if (n > 1) (n - 1) * spacing / maxSweep else 0.0)
        val sweep = if (n > 1) min(maxSweep, (n - 1) * spacing / radius) else 0.0
        val angles = List(n) { base - sweep / 2 + if (n > 1) it * sweep / (n - 1) else 0.0 }
            .let { if (cos(base) < 0) it.reversed() else it }
        chipCenters.clear()
        chips.forEachIndexed { index, chip ->
            val angle = angles[index]
            val tipX = center.x + radius * cos(angle)
            val tipY = center.y + radius * sin(angle)
            // Anchor the chip's inner edge on the spoke tip so labels read outward from the bubble.
            val left = (tipX - chip.width * (1 - cos(angle)) / 2).roundToInt()
                .coerceIn(area.left, max(area.left, area.right - chip.width))
            val top = (tipY - chip.height * (1 - sin(angle)) / 2).roundToInt()
                .coerceIn(area.top, max(area.top, area.bottom - chip.height))
            chip.translationX = (left - origin[0]).toFloat()
            chip.translationY = (top - origin[1]).toFloat()
            chipCenters += PointF(left + chip.width / 2f, top + chip.height / 2f)
            chip.animate().alpha(1f).setDuration(90).start()
        }
        view.origin = PointF(origin[0].toFloat(), origin[1].toFloat())
        view.invalidate()
    }

    private fun style() {
        chips.forEachIndexed { index, chip ->
            val selected = index == highlighted
            val secondary = spokes[index].secondary
            chip.setTextColor(if (selected) accentText else if (secondary) 0xFFC8D4E0.toInt() else Color.WHITE)
            chip.background = GradientDrawable().apply {
                setColor(if (selected) accent else if (secondary) 0xE6202B35.toInt() else 0xF0344450.toInt())
                cornerRadius = dp(20).toFloat()
            }
            chip.scaleX = if (selected) 1.08f else 1f
            chip.scaleY = chip.scaleX
        }
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()

    private inner class Layer(context: Context) : FrameLayout(context) {
        var origin: PointF? = null
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(2).toFloat(); strokeCap = Paint.Cap.ROUND }

        init { setWillNotDraw(false) }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val offset = origin ?: return
            val cx = center.x - offset.x
            val cy = center.y - offset.y
            chipCenters.forEachIndexed { index, point ->
                line.color = if (index == highlighted) accent else 0x66FFFFFF
                canvas.drawLine(cx, cy, point.x - offset.x, point.y - offset.y, line)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            return true
        }

        override fun performClick(): Boolean = super.performClick()
    }
}
