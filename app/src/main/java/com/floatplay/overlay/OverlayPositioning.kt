package com.floatplay.overlay

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import kotlin.math.roundToInt

/** Logical screen orientation derived directly from display bounds. */
enum class ScreenOrientation(val keySuffix: String) {
    PORTRAIT("portrait"),
    LANDSCAPE("landscape");

    val other: ScreenOrientation
        get() = if (this == PORTRAIT) LANDSCAPE else PORTRAIT

    companion object {
        @JvmStatic
        fun fromSize(width: Int, height: Int): ScreenOrientation =
            if (width > height) LANDSCAPE else PORTRAIT
    }
}

/** Pure-Kotlin screen rectangle for JVM-testable overlay positioning. */
data class ScreenRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    fun toRect(): Rect = Rect(left, top, right, bottom)

    companion object {
        @JvmStatic
        fun fromRect(rect: Rect): ScreenRect = ScreenRect(rect.left, rect.top, rect.right, rect.bottom)
    }
}

/** Position within a widget's movable safe-area range, normalized to [0f, 1f] on each axis. */
data class NormalizedPosition(val xFraction: Float, val yFraction: Float) {
    fun clamped(): NormalizedPosition = NormalizedPosition(
        xFraction.coerceIn(0f, 1f),
        yFraction.coerceIn(0f, 1f),
    )
}

/** Default normalized positions for every floating tool (consistent with initial layouts). */
object OverlayDefaults {
    @JvmField val PLAY = NormalizedPosition(1.0f, 0.50f)
    @JvmField val ROTATE = NormalizedPosition(1.0f, 0.62f)
    @JvmField val BRIGHTNESS = NormalizedPosition(1.0f, 0.74f)
    @JvmField val MASTER = NormalizedPosition(1.0f, 0.33f)
    @JvmField val TABS = NormalizedPosition(1.0f, 0.67f)
    @JvmField val PHOTOS = NormalizedPosition(1.0f, 0.33f)
    @JvmField val MACROS = NormalizedPosition(1.0f, 0.33f)
    @JvmField val SNIPPETS = NormalizedPosition(0.0f, 0.67f)
    @JvmField val SPEAK = NormalizedPosition(1.0f, 0.50f)
    @JvmField val EDGE_TREE = NormalizedPosition(0.0f, ToolSettings.DEFAULT_EDGE_Y_RATIO)
}

/** Pure coordinate-mapping and legacy-migration math shared by all floating tools. */
object OverlayPositionMath {
    fun toPixels(
        position: NormalizedPosition,
        safe: ScreenRect,
        widthPx: Int,
        heightPx: Int,
    ): Pair<Int, Int> {
        val clamped = position.clamped()
        val maxX = (safe.right - widthPx).coerceAtLeast(safe.left)
        val maxY = (safe.bottom - heightPx).coerceAtLeast(safe.top)
        val x = safe.left + (clamped.xFraction * (maxX - safe.left)).roundToInt()
        val y = safe.top + (clamped.yFraction * (maxY - safe.top)).roundToInt()
        return x to y
    }

    fun fromPixels(
        x: Int,
        y: Int,
        safe: ScreenRect,
        widthPx: Int,
        heightPx: Int,
    ): NormalizedPosition {
        val spanX = (safe.right - widthPx - safe.left).coerceAtLeast(0)
        val spanY = (safe.bottom - heightPx - safe.top).coerceAtLeast(0)
        val xf = if (spanX > 0) ((x - safe.left).toFloat() / spanX.toFloat()).coerceIn(0f, 1f) else 0.5f
        val yf = if (spanY > 0) ((y - safe.top).toFloat() / spanY.toFloat()).coerceIn(0f, 1f) else 0.5f
        return NormalizedPosition(xf, yf)
    }

    fun clampPixels(
        x: Int,
        y: Int,
        safe: ScreenRect,
        widthPx: Int,
        heightPx: Int,
    ): Pair<Int, Int> {
        val maxX = (safe.right - widthPx).coerceAtLeast(safe.left)
        val maxY = (safe.bottom - heightPx).coerceAtLeast(safe.top)
        return x.coerceIn(safe.left, maxX) to y.coerceIn(safe.top, maxY)
    }

    /**
     * Converts a legacy raw-pixel coordinate into a [NormalizedPosition] and the orientation it
     * most likely originated in. If the stored coordinate exceeds the current screen bounds (for
     * example, a portrait `y = 2100` migrated while the device is held in `2400x1080` landscape),
     * we normalize against the transposed screen bounds and record it under the other orientation
     * so the original position is preserved rather than crushed to `1.0f`.
     */
    fun migrateLegacyPixels(
        legacyX: Int,
        legacyY: Int,
        currentBounds: ScreenRect,
        currentSafe: ScreenRect,
        widthPx: Int,
        heightPx: Int,
    ): Pair<ScreenOrientation, NormalizedPosition> {
        val currentOrientation = ScreenOrientation.fromSize(currentBounds.width, currentBounds.height)
        val fitsCurrent = legacyX <= currentBounds.right && legacyY <= currentBounds.bottom
        if (fitsCurrent) {
            return currentOrientation to fromPixels(legacyX, legacyY, currentSafe, widthPx, heightPx)
        }
        val transposed = ScreenRect(
            left = 0,
            top = 0,
            right = currentBounds.height,
            bottom = currentBounds.width,
        )
        return currentOrientation.other to fromPixels(legacyX, legacyY, transposed, widthPx, heightPx)
    }
}

/** Minimal key-value abstraction so [OverlayPositionStore] can be tested on the JVM. */
interface PositionPrefs {
    fun contains(key: String): Boolean
    fun getFloat(key: String, defaultValue: Float): Float
    fun putFloats(vararg entries: Pair<String, Float>)
    fun remove(vararg keys: String)
}

internal class SharedPrefsPositionPrefs(private val prefs: SharedPreferences) : PositionPrefs {
    override fun contains(key: String): Boolean = prefs.contains(key)
    override fun getFloat(key: String, defaultValue: Float): Float = prefs.getFloat(key, defaultValue)
    override fun putFloats(vararg entries: Pair<String, Float>) {
        val editor = prefs.edit()
        for ((k, v) in entries) editor.putFloat(k, v)
        editor.apply()
    }

    override fun remove(vararg keys: String) {
        val editor = prefs.edit()
        for (k in keys) editor.remove(k)
        editor.apply()
    }
}

/**
 * Per-orientation normalized position store with proportional mirroring fallback.
 *
 * Resolution order for `(toolId, orientation)`:
 * 1. Saved position for [orientation] (if the user explicitly dragged the tool in this orientation).
 * 2. Saved position for [orientation.other] (mirrored proportionally without writing an override,
 *    so subsequent drags in the other orientation continue mirroring cleanly).
 * 3. One-time legacy migration from [legacyMigrator], if any.
 * 4. [default].
 */
class OverlayPositionStore(private val prefs: PositionPrefs) {
    fun hasSaved(toolId: String, orientation: ScreenOrientation): Boolean =
        prefs.contains(keyX(toolId, orientation)) && prefs.contains(keyY(toolId, orientation))

    fun readSaved(toolId: String, orientation: ScreenOrientation): NormalizedPosition? {
        if (!hasSaved(toolId, orientation)) return null
        return NormalizedPosition(
            prefs.getFloat(keyX(toolId, orientation), 0.5f),
            prefs.getFloat(keyY(toolId, orientation), 0.5f),
        ).clamped()
    }

    fun resolve(
        toolId: String,
        orientation: ScreenOrientation,
        default: NormalizedPosition,
        legacyMigrator: (() -> Pair<ScreenOrientation, NormalizedPosition>?)? = null,
    ): NormalizedPosition {
        readSaved(toolId, orientation)?.let { return it }
        readSaved(toolId, orientation.other)?.let { return it }
        if (legacyMigrator != null) {
            val migrated = legacyMigrator()
            if (migrated != null) {
                val (migratedOrientation, position) = migrated
                save(toolId, migratedOrientation, position)
                return position.clamped()
            }
        }
        return default.clamped()
    }

    fun save(toolId: String, orientation: ScreenOrientation, position: NormalizedPosition) {
        val clamped = position.clamped()
        prefs.putFloats(
            keyX(toolId, orientation) to clamped.xFraction,
            keyY(toolId, orientation) to clamped.yFraction,
        )
    }

    fun clear(toolId: String) {
        prefs.remove(
            keyX(toolId, ScreenOrientation.PORTRAIT),
            keyY(toolId, ScreenOrientation.PORTRAIT),
            keyX(toolId, ScreenOrientation.LANDSCAPE),
            keyY(toolId, ScreenOrientation.LANDSCAPE),
        )
    }

    companion object {
        fun keyX(toolId: String, orientation: ScreenOrientation): String =
            "pos_${toolId}_${orientation.keySuffix}_x"

        fun keyY(toolId: String, orientation: ScreenOrientation): String =
            "pos_${toolId}_${orientation.keySuffix}_y"
    }
}

/**
 * Android WindowManager bridge that gives every floating overlay the exact same coordinate space,
 * inset handling, clamping, and per-orientation persistence.
 */
object OverlayWindowHelper {
    @JvmStatic
    fun store(context: Context): OverlayPositionStore =
        OverlayPositionStore(SharedPrefsPositionPrefs(ToolSettings.prefs(context)))

    @JvmStatic
    fun bounds(windowManager: WindowManager): ScreenRect =
        ScreenRect.fromRect(windowManager.currentWindowMetrics.bounds)

    @JvmStatic
    fun safeArea(windowManager: WindowManager): ScreenRect {
        val metrics = windowManager.currentWindowMetrics
        val rect = metrics.bounds
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        val left = rect.left + insets.left
        val top = rect.top + insets.top
        val right = (rect.right - insets.right).coerceAtLeast(left)
        val bottom = (rect.bottom - insets.bottom).coerceAtLeast(top)
        return ScreenRect(left, top, right, bottom)
    }

    @JvmStatic
    fun orientation(windowManager: WindowManager): ScreenOrientation {
        val rect = windowManager.currentWindowMetrics.bounds
        return ScreenOrientation.fromSize(rect.width(), rect.height())
    }

    @JvmStatic
    fun orientation(context: Context): ScreenOrientation {
        val wm = context.getSystemService(WindowManager::class.java)
        if (wm != null) return orientation(wm)
        val metrics = context.resources.displayMetrics
        return ScreenOrientation.fromSize(metrics.widthPixels, metrics.heightPixels)
    }

    /**
     * Applies a uniform physical screen coordinate space to an overlay window so `params.x/y`,
     * `MotionEvent.rawX/rawY`, `getLocationOnScreen`, and `currentWindowMetrics` agree 1:1 in
     * both portrait and landscape (including 180-degree cutout flips).
     */
    @JvmStatic
    fun configureOverlayParams(params: WindowManager.LayoutParams) {
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        params.gravity = Gravity.TOP or Gravity.getAbsoluteGravity(Gravity.START, View.LAYOUT_DIRECTION_LTR)
        params.setFitInsetsTypes(0)
        params.layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    @JvmStatic
    @JvmOverloads
    fun place(
        context: Context,
        toolId: String,
        windowManager: WindowManager,
        params: WindowManager.LayoutParams,
        widthPx: Int,
        heightPx: Int,
        defaultPosition: NormalizedPosition,
        hasLegacy: Boolean = false,
        legacyX: Int = 0,
        legacyY: Int = 0,
    ): NormalizedPosition {
        val currentBounds = bounds(windowManager)
        val currentSafe = safeArea(windowManager)
        val currentOrientation = ScreenOrientation.fromSize(currentBounds.width, currentBounds.height)
        val resolved = store(context).resolve(
            toolId = toolId,
            orientation = currentOrientation,
            default = defaultPosition,
            legacyMigrator = if (hasLegacy) {
                {
                    OverlayPositionMath.migrateLegacyPixels(
                        legacyX = legacyX,
                        legacyY = legacyY,
                        currentBounds = currentBounds,
                        currentSafe = currentSafe,
                        widthPx = widthPx,
                        heightPx = heightPx,
                    )
                }
            } else {
                null
            },
        )
        val (x, y) = OverlayPositionMath.toPixels(resolved, currentSafe, widthPx, heightPx)
        params.x = x
        params.y = y
        return resolved
    }

    @JvmStatic
    fun clamp(
        windowManager: WindowManager,
        params: WindowManager.LayoutParams,
        widthPx: Int,
        heightPx: Int,
    ) {
        val (x, y) = OverlayPositionMath.clampPixels(
            params.x,
            params.y,
            safeArea(windowManager),
            widthPx,
            heightPx,
        )
        params.x = x
        params.y = y
    }

    @JvmStatic
    fun save(
        context: Context,
        toolId: String,
        windowManager: WindowManager,
        x: Int,
        y: Int,
        widthPx: Int,
        heightPx: Int,
    ): NormalizedPosition {
        val currentOrientation = orientation(windowManager)
        val normalized = OverlayPositionMath.fromPixels(
            x = x,
            y = y,
            safe = safeArea(windowManager),
            widthPx = widthPx,
            heightPx = heightPx,
        )
        store(context).save(toolId, currentOrientation, normalized)
        return normalized
    }
}
