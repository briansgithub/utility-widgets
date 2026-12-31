package com.floatplay.overlay

import android.content.Context

object ToolSettings {
    const val MAX_TAPS = 8
    const val TAP_WINDOW_MS = 450L
    const val DEFAULT_COLOR = 0xFF167D8D.toInt()

    val tools = listOf(
        OverlayService.WIDGET_PLAY, OverlayService.WIDGET_ROTATE, OverlayService.WIDGET_BRIGHTNESS,
        OverlayService.WIDGET_TABS, OverlayService.WIDGET_PHOTOS, OverlayService.WIDGET_MACROS,
        OverlayService.WIDGET_SNIPPETS, OverlayService.WIDGET_SPEAK,
    )

    fun taps(context: Context, tool: String): Int {
        val prefs = prefs(context)
        val default = when (tool) {
            OverlayService.WIDGET_PLAY -> 1
            OverlayService.WIDGET_ROTATE -> 2
            OverlayService.WIDGET_BRIGHTNESS -> listOf(3, 4, 5, 1, 2).first {
                it != prefs.getInt("play_taps", 1) && it != prefs.getInt("rotate_taps", 2)
            }
            OverlayService.WIDGET_TABS -> defaultTabsTapCount(setOf(
                taps(context, OverlayService.WIDGET_PLAY), taps(context, OverlayService.WIDGET_ROTATE),
                taps(context, OverlayService.WIDGET_BRIGHTNESS),
            ))
            OverlayService.WIDGET_PHOTOS -> defaultPhotosTapCount(setOf(
                taps(context, OverlayService.WIDGET_PLAY), taps(context, OverlayService.WIDGET_ROTATE),
                taps(context, OverlayService.WIDGET_BRIGHTNESS), taps(context, OverlayService.WIDGET_TABS),
            ))
            OverlayService.WIDGET_MACROS -> 6
            OverlayService.WIDGET_SNIPPETS -> 7
            OverlayService.WIDGET_SPEAK -> 8
            else -> MAX_TAPS
        }
        return prefs.getInt("${tool}_taps", default).coerceIn(1, MAX_TAPS)
    }

    internal fun defaultTabsTapCount(used: Set<Int>): Int = listOf(4, 5, 3, 2, 1).first { it !in used }

    internal fun defaultPhotosTapCount(used: Set<Int>): Int = listOf(5, 4, 3, 2, 1).first { it !in used }

    fun minSize(tool: String) = when (tool) {
        OverlayService.WIDGET_BRIGHTNESS -> 64
        OverlayService.WIDGET_MACROS -> 48
        else -> 40
    }
    fun maxSize(tool: String) = if (tool == OverlayService.WIDGET_BRIGHTNESS) 160 else 96

    fun size(context: Context, tool: String): Int = prefs(context)
        .getInt("${tool}_size", when (tool) {
            OverlayService.WIDGET_BRIGHTNESS -> 96
            OverlayService.WIDGET_SNIPPETS -> 44
            OverlayService.WIDGET_SPEAK -> 48
            OverlayService.WIDGET_MASTER -> 48
            else -> 56
        })
        .coerceIn(minSize(tool), maxSize(tool))

    fun color(context: Context, tool: String): Int = prefs(context)
        .getInt("${tool}_color", defaultColor(tool))

    fun defaultColor(tool: String): Int = when (tool) {
        OverlayService.WIDGET_PLAY -> 0xFF16168D.toInt()
        OverlayService.WIDGET_ROTATE -> 0xFFFFC926.toInt()
        OverlayService.WIDGET_TABS -> 0xFF919191.toInt()
        OverlayService.WIDGET_PHOTOS -> 0xFF188038.toInt()
        OverlayService.WIDGET_SNIPPETS -> 0xFF405ABA.toInt()
        OverlayService.WIDGET_SPEAK -> 0xFF5E35B1.toInt()
        OverlayService.WIDGET_EDGE_TREE -> DEFAULT_EDGE_COLOR
        else -> DEFAULT_COLOR
    }

    @Volatile private var cachedPrefs: android.content.SharedPreferences? = null

    fun prefs(context: Context): android.content.SharedPreferences {
        cachedPrefs?.let { return it }
        synchronized(this) {
            cachedPrefs?.let { return it }
            return context.applicationContext
                .getSharedPreferences(OverlayService.PREFS, Context.MODE_PRIVATE)
                .also { cachedPrefs = it }
        }
    }

    const val KEY_SPEAK_MODE = "speak_mode"
    const val KEY_SPEAK_ENGINE = "speak_engine"
    const val KEY_SPEAK_AUTO_OFF = "speak_auto_turn_off"

    fun speakMode(context: Context): SpeakMode =
        SpeakMode.fromPref(prefs(context).getString(KEY_SPEAK_MODE, SpeakMode.SINGLE_ITEM.prefValue))

    fun setSpeakMode(context: Context, mode: SpeakMode) {
        prefs(context).edit().putString(KEY_SPEAK_MODE, mode.prefValue).apply()
    }

    fun speakEngine(context: Context): SpeakEngine =
        SpeakEngine.fromPref(prefs(context).getString(KEY_SPEAK_ENGINE, SpeakEngine.POPUP.prefValue))

    fun setSpeakEngine(context: Context, engine: SpeakEngine) {
        prefs(context).edit().putString(KEY_SPEAK_ENGINE, engine.prefValue).apply()
    }

    fun speakAutoTurnOff(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SPEAK_AUTO_OFF, false)

    fun setSpeakAutoTurnOff(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SPEAK_AUTO_OFF, enabled).apply()
    }

    const val KEY_EDGE_SIDE = "edge_tree_side"
    const val KEY_EDGE_Y_RATIO = "edge_tree_y_ratio"
    const val KEY_EDGE_HEIGHT = "edge_tree_height"
    const val KEY_EDGE_OPACITY = "edge_tree_opacity"
    const val DEFAULT_EDGE_Y_RATIO = 0.74f
    const val MIN_EDGE_HEIGHT = 56
    const val MAX_EDGE_HEIGHT = 112
    const val DEFAULT_EDGE_HEIGHT = 76
    const val MIN_EDGE_OPACITY = 10
    const val MAX_EDGE_OPACITY = 100
    const val DEFAULT_EDGE_OPACITY = 90
    const val DEFAULT_EDGE_COLOR = 0xFF6EDAE5.toInt()

    private fun edgeTreePosition(
        context: Context,
        orientation: ScreenOrientation,
    ): NormalizedPosition {
        val legacyPrefs = prefs(context)
        return OverlayWindowHelper.store(context).resolve(
            toolId = OverlayService.WIDGET_EDGE_TREE,
            orientation = orientation,
            default = OverlayDefaults.EDGE_TREE,
            legacyMigrator = {
                if (legacyPrefs.contains(KEY_EDGE_SIDE) || legacyPrefs.contains(KEY_EDGE_Y_RATIO)) {
                    val side = EdgeSide.fromPref(legacyPrefs.getString(KEY_EDGE_SIDE, EdgeSide.LEFT.prefValue))
                    val yRatio = legacyPrefs.getFloat(KEY_EDGE_Y_RATIO, DEFAULT_EDGE_Y_RATIO).coerceIn(0.08f, 0.92f)
                    val xFraction = if (side == EdgeSide.LEFT) 0f else 1f
                    orientation to NormalizedPosition(xFraction, yRatio)
                } else {
                    null
                }
            },
        )
    }

    fun edgeTreeSide(
        context: Context,
        orientation: ScreenOrientation = OverlayWindowHelper.orientation(context),
    ): EdgeSide = if (edgeTreePosition(context, orientation).xFraction < 0.5f) EdgeSide.LEFT else EdgeSide.RIGHT

    fun edgeTreeYRatio(
        context: Context,
        orientation: ScreenOrientation = OverlayWindowHelper.orientation(context),
    ): Float = edgeTreePosition(context, orientation).yFraction.coerceIn(0.08f, 0.92f)

    fun setEdgeTreePosition(
        context: Context,
        side: EdgeSide,
        yRatio: Float,
        orientation: ScreenOrientation = OverlayWindowHelper.orientation(context),
    ) {
        val xFraction = if (side == EdgeSide.LEFT) 0f else 1f
        OverlayWindowHelper.store(context).save(
            OverlayService.WIDGET_EDGE_TREE,
            orientation,
            NormalizedPosition(xFraction, yRatio.coerceIn(0.08f, 0.92f)),
        )
    }

    fun resetEdgeTreePosition(context: Context) {
        OverlayWindowHelper.store(context).clear(OverlayService.WIDGET_EDGE_TREE)
        prefs(context).edit()
            .remove(KEY_EDGE_SIDE)
            .remove(KEY_EDGE_Y_RATIO)
            .apply()
    }

    fun edgeTreeHeight(context: Context): Int =
        prefs(context).getInt(KEY_EDGE_HEIGHT, DEFAULT_EDGE_HEIGHT).coerceIn(MIN_EDGE_HEIGHT, MAX_EDGE_HEIGHT)

    fun setEdgeTreeHeight(context: Context, heightDp: Int) {
        prefs(context).edit()
            .putInt(KEY_EDGE_HEIGHT, heightDp.coerceIn(MIN_EDGE_HEIGHT, MAX_EDGE_HEIGHT))
            .apply()
    }

    fun edgeTreeOpacity(context: Context): Int =
        prefs(context).getInt(KEY_EDGE_OPACITY, DEFAULT_EDGE_OPACITY).coerceIn(MIN_EDGE_OPACITY, MAX_EDGE_OPACITY)

    fun setEdgeTreeOpacity(context: Context, opacityPercent: Int) {
        prefs(context).edit()
            .putInt(KEY_EDGE_OPACITY, opacityPercent.coerceIn(MIN_EDGE_OPACITY, MAX_EDGE_OPACITY))
            .apply()
    }

    fun edgeTreeColor(context: Context): Int =
        prefs(context).getInt("${OverlayService.WIDGET_EDGE_TREE}_color", DEFAULT_EDGE_COLOR)
}
