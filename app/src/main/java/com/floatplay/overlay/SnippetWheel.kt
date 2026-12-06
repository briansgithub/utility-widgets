package com.floatplay.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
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
internal class SnippetWheel(
    private val context: Context,
    private val manager: WindowManager,
    // Accessibility services use their own overlay type; a plain service needs an app overlay.
    private val windowType: Int = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
) {
    data class Spoke(
        val label: String,
        val description: String,
        val secondary: Boolean = false,
        val icon: Int = 0,
        /** Icon-only round button (no label) filled with this colour while not highlighted; 0 uses the default chip fill. */
        val fill: Int = 0,
        val iconOnly: Boolean = false,
        /** Shows an on/off dot on an icon-only button; null hides it. */
        val enabled: Boolean? = null,
        val run: () -> Unit,
    )

    private var layer: Layer? = null
    private var spokes = emptyList<Spoke>()
    private val chips = mutableListOf<View>()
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
            setBackgroundColor(if (sticky) 0x24000000 else 0x33000000)
            alpha = 0f
            setOnClickListener { dismiss() }
        }
        spokes.forEachIndexed { index, spoke ->
            val height = dp(if (spoke.secondary) 34 else 38)
            val chip: View = if (spoke.iconOnly) StateImageView(context).apply {
                enabled = spoke.enabled
                setImageResource(spoke.icon)
                contentDescription = spoke.description
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                val inset = dp(12)
                setPadding(inset, inset, inset, inset)
                outlineProvider = ViewOutlineProvider.BACKGROUND
                alpha = 0f
                isClickable = true
                setOnClickListener { choose(index) }
            } else TextView(context).apply {
                text = spoke.label
                contentDescription = spoke.description
                textSize = if (spoke.secondary) 12f else 13.5f
                typeface = Typeface.create(if (spoke.secondary) "sans-serif" else "sans-serif-medium", Typeface.NORMAL)
                includeFontPadding = false
                letterSpacing = if (spoke.secondary) 0.01f else -0.01f
                maxWidth = dp(176)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                minHeight = height
                minWidth = dp(if (spoke.secondary) 64 else 56)
                setPadding(dp(if (spoke.secondary) 13 else 16), 0, dp(if (spoke.secondary) 13 else 16), 0)
                outlineProvider = ViewOutlineProvider.BACKGROUND
                elevation = dp(if (spoke.secondary) 3 else 4).toFloat()
                alpha = 0f
                isClickable = true
                setOnClickListener { choose(index) }
                if (spoke.icon != 0) {
                    val icon = context.getDrawable(spoke.icon)?.mutate()?.apply { setBounds(0, 0, dp(18), dp(18)) }
                    setCompoundDrawablesRelative(icon, null, null, null)
                    compoundDrawablePadding = dp(8)
                    setPadding(dp(12), 0, dp(16), 0)
                }
            }
            chips += chip
            if (spoke.iconOnly) view.addView(chip, FrameLayout.LayoutParams(dp(48), dp(48)))
            else view.addView(chip, FrameLayout.LayoutParams(-2, height))
        }
        style(animate = false)
        val params = WindowManager.LayoutParams(-1, -1, windowType,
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
        view.animate().alpha(1f).setDuration(110).start()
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
        style(animate = true)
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
        val pad = dp(10)
        // Fan the spokes toward the middle of the screen; a bubble on an edge gets a half circle.
        val base = atan2(area.exactCenterY() - center.y, area.exactCenterX() - center.x).toDouble()
        val maxSweep = Math.toRadians(if (n > 6) 170.0 else 150.0)
        val spacing = dp(50).toDouble()
        val radius = max(dp(108).toDouble(), if (n > 1) (n - 1) * spacing / maxSweep else 0.0)
        val sweep = if (n > 1) min(maxSweep, (n - 1) * spacing / radius) else 0.0
        val angles = List(n) { base - sweep / 2 + if (n > 1) it * sweep / (n - 1) else 0.0 }
            .let { if (cos(base) < 0) it.reversed() else it }
        val interpolator = DecelerateInterpolator(2.2f)
        chipCenters.clear()
        chips.forEachIndexed { index, chip ->
            val angle = angles[index]
            val tipX = center.x + radius * cos(angle)
            val tipY = center.y + radius * sin(angle)
            // Anchor the chip's inner edge on the spoke tip so labels read outward from the bubble.
            val minLeft = area.left + pad
            val maxLeft = max(minLeft, area.right - pad - chip.width)
            val minTop = area.top + pad
            val maxTop = max(minTop, area.bottom - pad - chip.height)
            val left = (tipX - chip.width * (1 - cos(angle)) / 2).roundToInt().coerceIn(minLeft, maxLeft)
            val top = (tipY - chip.height * (1 - sin(angle)) / 2).roundToInt().coerceIn(minTop, maxTop)
            val finalX = (left - origin[0]).toFloat()
            val finalY = (top - origin[1]).toFloat()
            val hubX = center.x - origin[0] - chip.width / 2f
            val hubY = center.y - origin[1] - chip.height / 2f
            chip.translationX = finalX + (hubX - finalX) * 0.28f
            chip.translationY = finalY + (hubY - finalY) * 0.28f
            chip.scaleX = 0.84f
            chip.scaleY = 0.84f
            chipCenters += PointF(left + chip.width / 2f, top + chip.height / 2f)
            chip.animate()
                .translationX(finalX)
                .translationY(finalY)
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setStartDelay((index * 10L).coerceAtMost(60L))
                .setDuration(140)
                .setInterpolator(interpolator)
                .start()
        }
        view.origin = PointF(origin[0].toFloat(), origin[1].toFloat())
        view.invalidate()
    }

    private fun style(animate: Boolean) {
        val accentRim = if (Color.luminance(accent) > 0.48f) 0x33000000 else 0x59FFFFFF
        val stroke = dp(1).coerceAtLeast(1)
        chips.forEachIndexed { index, chip ->
            val selected = index == highlighted
            val secondary = spokes[index].secondary
            if (chip is ImageView) {
                val spoke = spokes[index]
                val fill = if (selected) accent else if (spoke.fill != 0) spoke.fill else 0xE0161E26.toInt()
                val bright = Color.luminance(fill) > 0.4f
                chip.setColorFilter(if (selected) accentText else if (spoke.fill == 0) 0xFFB8C7D6.toInt() else if (bright) Color.BLACK else Color.WHITE)
                chip.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(fill)
                    setStroke(if (spoke.fill != 0 || selected) dp(2) else stroke, if (selected) accentRim else if (spoke.fill != 0) Color.WHITE else 0x1FFFFFFF)
                }
                chip.elevation = dp(if (selected) 8 else 4).toFloat()
                if (animate) {
                    val targetScale = if (selected) 1.12f else if (highlighted >= 0) 0.95f else 1f
                    val targetAlpha = if (selected || highlighted < 0) 1f else 0.78f
                    chip.animate().scaleX(targetScale).scaleY(targetScale).alpha(targetAlpha).setDuration(80).start()
                }
                return@forEachIndexed
            }
            chip as TextView
            val text = if (selected) accentText else if (secondary) 0xFFB8C7D6.toInt() else 0xFFF4F7FA.toInt()
            chip.setTextColor(text)
            chip.compoundDrawablesRelative[0]?.setTint(text)
            chip.background = GradientDrawable().apply {
                setColor(if (selected) accent else if (secondary) 0xE0161E26.toInt() else 0xF21E2832.toInt())
                cornerRadius = dp(if (secondary) 17 else 19).toFloat()
                setStroke(stroke, if (selected) accentRim else if (secondary) 0x1FFFFFFF else 0x2EFFFFFF)
            }
            chip.elevation = dp(if (selected) 8 else if (secondary) 3 else 4).toFloat()
            if (animate) {
                val targetScale = if (selected) 1.07f else if (highlighted >= 0) 0.97f else 1f
                val targetAlpha = if (selected || highlighted < 0) 1f else 0.78f
                chip.animate().scaleX(targetScale).scaleY(targetScale).alpha(targetAlpha).setDuration(80).start()
            }
        }
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()

    private fun dpF(value: Float) = value * context.resources.displayMetrics.density

    companion object {
        /** How long a press must last before the wheel opens under the finger. */
        const val HOLD_MS = 200L
    }

    /** Icon button with a small status dot in its top-right corner: green when on, hollow when off. */
    private inner class StateImageView(context: Context) : ImageView(context) {
        var enabled: Boolean? = null
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val on = enabled ?: return
            val r = dpF(6f)
            val cx = width - r - dpF(1f)
            val cy = r + dpF(1f)
            paint.style = Paint.Style.FILL
            paint.color = 0xFF161E26.toInt()
            canvas.drawCircle(cx, cy, r + dpF(1.5f), paint)
            paint.color = if (on) 0xFF3DDC84.toInt() else 0xFF6B7885.toInt()
            canvas.drawCircle(cx, cy, r, paint)
            if (!on) {
                paint.color = 0xFF161E26.toInt()
                canvas.drawCircle(cx, cy, r - dpF(2f), paint)
            }
        }
    }

    private inner class Layer(context: Context) : FrameLayout(context) {
        var origin: PointF? = null
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        private val hubFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val hubStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpF(1.25f)
        }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        init { setWillNotDraw(false) }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val offset = origin ?: return
            val cx = center.x - offset.x
            val cy = center.y - offset.y
            val hubR = dpF(26f)

            hubFill.color = if (highlighted >= 0) 0x0DFFFFFF else 0x1AFFFFFF
            hubStroke.color = if (highlighted >= 0) 0x2EFFFFFF else 0x45FFFFFF
            canvas.drawCircle(cx, cy, hubR, hubFill)
            canvas.drawCircle(cx, cy, hubR, hubStroke)

            chipCenters.forEachIndexed { index, point ->
                val px = point.x - offset.x
                val py = point.y - offset.y
                val dx = px - cx
                val dy = py - cy
                val dist = hypot(dx, dy)
                if (dist <= hubR) return@forEachIndexed
                val sx = cx + dx / dist * hubR
                val sy = cy + dy / dist * hubR
                val selected = index == highlighted
                line.strokeWidth = dpF(if (selected) 2.5f else 1.25f)
                line.color = when {
                    selected -> accent
                    highlighted >= 0 -> 0x24FFFFFF
                    else -> 0x42FFFFFF
                }
                canvas.drawLine(sx, sy, px, py, line)
                if (selected) {
                    dot.color = accent
                    canvas.drawCircle(sx, sy, dpF(3.2f), dot)
                }
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            return true
        }

        override fun performClick(): Boolean = super.performClick()
    }
}
