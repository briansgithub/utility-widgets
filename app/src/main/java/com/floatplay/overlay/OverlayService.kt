package com.floatplay.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.PixelFormat
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ImageView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.roundToInt

class OverlayService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager
    private lateinit var rotationObserver: DisplayRotationObserver
    private lateinit var params: WindowManager.LayoutParams
    private var bubble: View? = null
    private var iconView: ImageView? = null
    private var rotateBubble: View? = null
    private var brightnessBubble: BrightnessBubble? = null
    private var rotateParams: WindowManager.LayoutParams? = null
    private var sessionsListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    private val controllerCallbacks = mutableListOf<Pair<MediaController, MediaController.Callback>>()
    private var tapCount = 0
    private val resolveTaps = Runnable {
        // With the tools wheel on, one tap shows or hides the wheel bubble instead of a tool.
        if (tapCount == 1 && masterEnabled(this)) {
            tapCount = 0
            val prefs = ToolSettings.prefs(this)
            prefs.edit().putBoolean(KEY_MASTER_SHOWN, !prefs.getBoolean(KEY_MASTER_SHOWN, true)).apply()
            syncTools()
            return@Runnable
        }
        val tool = ToolSettings.tools.firstOrNull {
            ToolSettings.taps(this, it) == tapCount
        }
        tapCount = 0
        if (tool == null) Toast.makeText(this, R.string.unassigned_taps, Toast.LENGTH_SHORT).show()
        else toggleTool(tool)
        syncTools()
    }
    private var masterBubble: View? = null
    private var masterParams: WindowManager.LayoutParams? = null
    private var edgeTreeOverlay: EdgeTreeOverlay? = null
    private val masterWheel by lazy {
        SnippetWheel(this, windowManager, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
    }
    // Session callbacks provide immediate updates. Also sample audio output for
    // players controlled by media keys or when notification access is unavailable.
    private val playbackRefresh = object : Runnable {
        override fun run() {
            if (bubble == null) return
            refreshIcon()
            mainHandler.postDelayed(this, 750)
        }
    }
    private var warmed = false
    private var pendingStart: Intent? = null
    private var dragging = false
    private var suppressClick = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0

    private val longPressRunnable = Runnable {
        if (!dragging && (bubble != null || rotateBubble != null || brightnessBubble != null)) {
            suppressClick = true
            Toast.makeText(this, R.string.bubble_hidden, Toast.LENGTH_SHORT).show()
            clearEnabled(this)
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        windowManager = getSystemService(WindowManager::class.java)
        rotationObserver = DisplayRotationObserver(this, windowManager, ::onDisplayMetricsChanged)
        rotationObserver.register()
        startInForeground()
        Thread({
            getSharedPreferences(PREFS, MODE_PRIVATE)
            BrightnessCalibration.preload()
            mainHandler.post {
                warmed = true
                val start = pendingStart
                pendingStart = null
                if (start != null || OverlayService.isRunning) syncTools()
            }
        }, "overlay-warmup").start()
        try {
            NotificationListenerService.requestRebind(MediaToggle.listenerComponent(this))
        } catch (error: RuntimeException) {
            Log.w(TAG, "Notification listener rebind failed", error)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::rotationObserver.isInitialized) rotationObserver.onConfigurationChanged()
    }

    private fun onDisplayMetricsChanged() {
        masterWheel.dismiss()
        edgeTreeOverlay?.reposition()
        bubble?.let { view ->
            placeToolView(view, params, WIDGET_PLAY, OverlayDefaults.PLAY)
        }
        rotateBubble?.let { view ->
            rotateParams?.let { lp ->
                placeToolView(view, lp, WIDGET_ROTATE, OverlayDefaults.ROTATE)
            }
        }
        masterBubble?.let { view ->
            masterParams?.let { lp ->
                placeToolView(view, lp, WIDGET_MASTER, OverlayDefaults.MASTER)
            }
        }
        brightnessBubble?.reposition()
    }

    private fun placeToolView(
        view: View,
        layout: WindowManager.LayoutParams,
        tool: String,
        defaultPos: NormalizedPosition,
    ) {
        OverlayWindowHelper.place(this, tool, windowManager, layout, layout.width, layout.height, defaultPos)
        try {
            windowManager.updateViewLayout(view, layout)
        } catch (_: RuntimeException) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            clearEnabled(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!overlayAllowed()) {
            Log.w(TAG, "Overlay permission missing")
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_WIDGET_TAP) {
            tapCount++
            mainHandler.removeCallbacks(resolveTaps)
            mainHandler.postDelayed(resolveTaps, ToolSettings.TAP_WINDOW_MS)
            return START_NOT_STICKY
        }
        if (!warmed) {
            pendingStart = intent ?: Intent()
            return START_STICKY
        }
        syncTools()
        return START_STICKY
    }

    private fun syncTools() {
        if (!overlayAllowed()) {
            stopSelf()
            return
        }
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (edgeTreeEnabled(this)) showEdgeTree() else removeEdgeTree()
        if (masterShown(this)) showMasterBubble() else removeMasterBubble()
        if (prefs.getBoolean(KEY_PLAY_ENABLED, false)) {
            showBubble()
            watchSessions()
        } else {
            removeBubble()
        }
        if (prefs.getBoolean(KEY_ROTATE_ENABLED, false) && Settings.System.canWrite(this)) showRotateBubble()
        else removeRotateBubble()
        if (prefs.getBoolean(KEY_BRIGHTNESS_ENABLED, false) && Settings.System.canWrite(this)) {
            if (brightnessBubble == null) {
                brightnessBubble = BrightnessBubble(this, windowManager) {
                    prefs.edit().putBoolean(KEY_BRIGHTNESS_ENABLED, false).apply()
                    syncTools()
                }
            }
            brightnessBubble?.show()
        } else {
            brightnessBubble?.remove()
            brightnessBubble = null
        }
        val tabsEnabled = prefs.getBoolean(KEY_TABS_ENABLED, false) && TabControls.accessibilityEnabled(this)
        val photosEnabled = prefs.getBoolean(KEY_PHOTOS_ENABLED, false) && PhotosCropService.accessibilityEnabled(this)
        val macroToolsEnabled = (prefs.getBoolean(KEY_MACROS_ENABLED, false) ||
            prefs.getBoolean(KEY_SNIPPETS_ENABLED, false) ||
            prefs.getBoolean(KEY_SPEAK_ENABLED, false)) &&
            MacroAccessibilityService.accessibilityEnabled(this)
        if (edgeTreeOverlay == null && masterBubble == null && bubble == null && rotateBubble == null && brightnessBubble == null &&
            !tabsEnabled && !photosEnabled && !macroToolsEnabled && tapCount == 0) stopSelf()
    }

    override fun onDestroy() {
        if (::rotationObserver.isInitialized) rotationObserver.unregister()
        mainHandler.removeCallbacksAndMessages(null)
        sessionsListener?.let { listener ->
            try {
                MediaToggle.sessionManager(this)?.removeOnActiveSessionsChangedListener(listener)
            } catch (_: RuntimeException) {
            }
        }
        sessionsListener = null
        clearControllerCallbacks()
        removeBubble()
        removeRotateBubble()
        removeMasterBubble()
        removeEdgeTree()
        brightnessBubble?.remove()
        brightnessBubble = null
        isRunning = false
        super.onDestroy()
    }

    private fun startInForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)

        val hide = PendingIntent.getService(
            this,
            1,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_media)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setContentIntent(hide)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun showBubble() {
        if (bubble != null) {
            applyAppearance(bubble!!, params, WIDGET_PLAY)
            refreshIcon()
            return
        }
        val size = dp(ToolSettings.size(this, WIDGET_PLAY))
        params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).also(OverlayWindowHelper::configureOverlayParams)
        placeBubble(size)

        val view = LayoutInflater.from(this).inflate(R.layout.overlay_bubble, null)
        iconView = view.findViewById(R.id.icon)
        applyAppearance(view, params, WIDGET_PLAY, false)
        view.setOnTouchListener(::onBubbleTouch)
        try {
            windowManager.addView(view, params)
        } catch (error: RuntimeException) {
            Log.e(TAG, "Could not add the floating button", error)
            stopSelf()
            return
        }
        bubble = view
        mainHandler.removeCallbacks(playbackRefresh)
        mainHandler.post(playbackRefresh)
        refreshIcon()
    }

    private fun showRotateBubble() {
        if (rotateBubble != null) {
            applyAppearance(rotateBubble!!, rotateParams!!, WIDGET_ROTATE)
            return
        }
        val size = dp(ToolSettings.size(this, WIDGET_ROTATE))
        val rotateParams = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).also { lp ->
            OverlayWindowHelper.configureOverlayParams(lp)
            val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
            val hasLegacy = prefs.contains(KEY_ROTATE_X) || prefs.contains(KEY_ROTATE_Y)
            OverlayWindowHelper.place(
                this,
                WIDGET_ROTATE,
                windowManager,
                lp,
                size,
                size,
                OverlayDefaults.ROTATE,
                hasLegacy = hasLegacy,
                legacyX = prefs.getInt(KEY_ROTATE_X, 0),
                legacyY = prefs.getInt(KEY_ROTATE_Y, 0),
            )
        }
        val view = LayoutInflater.from(this).inflate(R.layout.overlay_bubble, null)
        val icon = view.findViewById<ImageView>(R.id.icon)
        icon.setImageResource(R.drawable.ic_rotate)
        applyAppearance(view, rotateParams, WIDGET_ROTATE, false)
        view.contentDescription = getString(R.string.toggle_auto_rotate)
        view.setOnTouchListener { touchedView, event -> onRotateBubbleTouch(touchedView, event) }
        try {
            windowManager.addView(view, rotateParams)
            rotateBubble = view
            this.rotateParams = rotateParams
        } catch (error: RuntimeException) {
            Log.e(TAG, "Could not add the auto-rotate button", error)
        }
    }

    /** Flips one tool on or off, unless a permission it needs is missing. */
    private fun toggleTool(tool: String) {
        val prefs = ToolSettings.prefs(this)
        val key = enabledKey(tool)
        val enabled = !prefs.getBoolean(key, false)
        if (enabled && tool == WIDGET_TABS && !TabControls.accessibilityEnabled(this)) {
            Toast.makeText(this, R.string.tab_accessibility_needed, Toast.LENGTH_LONG).show()
        } else if (enabled && tool == WIDGET_PHOTOS && !PhotosCropService.accessibilityEnabled(this)) {
            Toast.makeText(this, R.string.photos_accessibility_needed, Toast.LENGTH_LONG).show()
        } else if (enabled && usesMacroAccess(tool) && !MacroAccessibilityService.accessibilityEnabled(this)) {
            Toast.makeText(this, R.string.macro_accessibility_needed, Toast.LENGTH_LONG).show()
        } else if (enabled && tool in listOf(WIDGET_ROTATE, WIDGET_BRIGHTNESS) && !Settings.System.canWrite(this)) {
            Toast.makeText(this, R.string.rotation_permission_needed, Toast.LENGTH_LONG).show()
        } else prefs.edit().putBoolean(key, enabled).apply()
    }

    private fun showMasterBubble() {
        masterBubble?.let { view ->
            applyAppearance(view, masterParams!!, WIDGET_MASTER)
            return
        }
        val size = dp(ToolSettings.size(this, WIDGET_MASTER))
        val layout = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).also { lp ->
            OverlayWindowHelper.configureOverlayParams(lp)
            val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
            val hasLegacy = prefs.contains(KEY_MASTER_X) || prefs.contains(KEY_MASTER_Y)
            OverlayWindowHelper.place(
                this,
                WIDGET_MASTER,
                windowManager,
                lp,
                size,
                size,
                OverlayDefaults.MASTER,
                hasLegacy = hasLegacy,
                legacyX = prefs.getInt(KEY_MASTER_X, 0),
                legacyY = prefs.getInt(KEY_MASTER_Y, 0),
            )
        }
        val view = LayoutInflater.from(this).inflate(R.layout.overlay_bubble, null)
        view.findViewById<ImageView>(R.id.icon).setImageResource(R.drawable.ic_tools)
        applyAppearance(view, layout, WIDGET_MASTER, false)
        view.contentDescription = getString(R.string.master_bubble_description)
        view.setOnTouchListener(masterTouch(layout))
        // Next to a screen edge the bubble sits in the Back-gesture zone; keep the touch for the wheel.
        view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            v.systemGestureExclusionRects = listOf(Rect(0, 0, v.width, v.height))
        }
        try {
            windowManager.addView(view, layout)
            masterBubble = view
            masterParams = layout
        } catch (error: RuntimeException) {
            Log.e(TAG, "Could not add the floating tools wheel", error)
        }
    }

    /** Tap: hides this bubble and every tool. Hold 200 ms: wheel opens under the finger, release on a tool. */
    private fun masterTouch(layout: WindowManager.LayoutParams): View.OnTouchListener {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var held = false
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        lateinit var target: View
        val hold = Runnable {
            held = true
            target.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            openMasterWheel(target, sticky = false)
        }
        return View.OnTouchListener { view, event ->
            target = view
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = layout.x
                    startY = layout.y
                    moved = false
                    held = false
                    view.postDelayed(hold, SnippetWheel.HOLD_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (held) masterWheel.track(event.rawX, event.rawY)
                    else if (moved || dx * dx + dy * dy > slop * slop) {
                        moved = true
                        view.removeCallbacks(hold)
                        layout.x = startX + dx.roundToInt()
                        layout.y = startY + dy.roundToInt()
                        OverlayWindowHelper.clamp(windowManager, layout, layout.width, layout.height)
                        windowManager.updateViewLayout(view, layout)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    view.removeCallbacks(hold)
                    when {
                        held -> masterWheel.release(event.rawX, event.rawY)
                        moved -> OverlayWindowHelper.save(
                            this,
                            WIDGET_MASTER,
                            windowManager,
                            layout.x,
                            layout.y,
                            layout.width,
                            layout.height,
                        )
                        else -> {
                            // Tap hides the wheel bubble and every tool; hold opens the wheel.
                            Toast.makeText(this, R.string.bubble_hidden, Toast.LENGTH_SHORT).show()
                            masterWheel.dismiss()
                            clearEnabled(this)
                            syncTools()
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(hold)
                    if (held) masterWheel.dismiss()
                }
            }
            true
        }
    }

    private fun openMasterWheel(view: View, sticky: Boolean) {
        val xy = IntArray(2).also(view::getLocationOnScreen)
        val center = PointF(xy[0] + view.width / 2f, xy[1] + view.height / 2f)
        val area = Rect(windowManager.currentWindowMetrics.bounds).apply {
            val insets = windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            left += insets.left
            right -= insets.right
            top += insets.top
            bottom -= insets.bottom
        }
        val prefs = ToolSettings.prefs(this)
        val spokes = ToolSettings.tools.map { tool ->
            val name = getString(toolName(tool))
            val on = prefs.getBoolean(enabledKey(tool), false)
            SnippetWheel.Spoke(
                label = getString(if (on) R.string.master_spoke_on else R.string.master_spoke_off, name),
                description = getString(if (on) R.string.master_spoke_turn_off else R.string.master_spoke_turn_on, name),
                secondary = !on,
                icon = toolIcon(tool),
                fill = if (on) ToolSettings.color(this, tool) else 0,
                iconOnly = true,
                enabled = on,
            ) {
                toggleTool(tool)
                syncTools()
            }
        }
        val color = ToolSettings.color(this, WIDGET_MASTER)
        val text = if (Color.luminance(color) > 0.48f) 0xFF10151C.toInt() else Color.WHITE
        masterWheel.show(center, area, spokes, color, text, sticky)
    }

    private fun removeMasterBubble() {
        masterWheel.dismiss()
        masterBubble?.let { view ->
            try { windowManager.removeView(view) } catch (_: RuntimeException) { }
        }
        masterBubble = null
        masterParams = null
    }

    private fun showEdgeTree() {
        val existing = edgeTreeOverlay ?: EdgeTreeOverlay(this, windowManager, ::buildEdgeTreeBranches, ::refreshEdgeTreeBranches).also {
            edgeTreeOverlay = it
        }
        existing.show()
    }

    private fun removeEdgeTree() {
        edgeTreeOverlay?.remove()
        edgeTreeOverlay = null
    }

    /** Full rebuild, including a fresh AI snapshot. Used for the asynchronous Edge tree refresh. */
    private fun refreshEdgeTreeBranches(): List<EdgeBranchSpec> = buildEdgeTreeBranches(cachedAiOnly = false)

    private fun buildEdgeTreeBranches(cachedAiOnly: Boolean = true): List<EdgeBranchSpec> {
        edgeTreeCachedAiOnly = cachedAiOnly
        val prefs = ToolSettings.prefs(this)
        fun toolLeaf(tool: String): EdgeLeafSpec {
            val active = prefs.getBoolean(enabledKey(tool), false)
            return EdgeLeafSpec(
                id = tool,
                label = getString(toolName(tool)),
                iconRes = toolIcon(tool),
                active = active,
                accentColor = ToolSettings.color(this, tool),
            ) {
                toggleTool(tool)
                syncTools()
            }
        }

        val uiUxTools = listOf(WIDGET_TABS, WIDGET_PHOTOS, WIDGET_MACROS, WIDGET_SNIPPETS)
        val systemTools = listOf(WIDGET_PLAY, WIDGET_ROTATE, WIDGET_BRIGHTNESS)
        val speakMode = ToolSettings.speakMode(this)
        val hoverSpeakActive = prefs.getBoolean(KEY_SPEAK_ENABLED, false)

        return listOf(
            // Topmost static node: Quick Journal voice recording (LarkBridge Journal)
            EdgeBranchSpec(
                id = EdgeBranchId.JOURNAL,
                label = getString(R.string.edge_branch_journal),
                iconRes = R.drawable.ic_journal,
                activeCount = 0,
                directAction = ::launchQuickJournal,
                children = emptyList(),
            ),
            // Sibling node with UI/UX tools: Gemini / AI Model switcher (models in Col 2, thinking levels in Col 3)
            buildAiModelBranch(),
            // UI/UX improvement tools
            EdgeBranchSpec(
                id = EdgeBranchId.UI_UX,
                label = getString(R.string.edge_branch_ui_ux),
                iconRes = R.drawable.ic_ui_tools,
                activeCount = uiUxTools.count { prefs.getBoolean(enabledKey(it), false) },
                children = uiUxTools.map(::toolLeaf),
            ),
            // Middle static node: bespoke Hover speak floating widget + its 3 speak-aloud modes
            EdgeBranchSpec(
                id = EdgeBranchId.HOVER_SPEAK,
                label = getString(R.string.edge_branch_speak),
                iconRes = R.drawable.ic_speak,
                activeCount = 0,
                directActive = hoverSpeakActive,
                accentColor = ToolSettings.color(this, WIDGET_SPEAK),
                directAction = {
                    toggleTool(WIDGET_SPEAK)
                    syncTools()
                },
                children = listOf(
                    EdgeLeafSpec(
                        id = "speak_mode_single",
                        label = getString(R.string.speak_mode_single_short),
                        iconRes = R.drawable.ic_mode_single,
                        active = speakMode == SpeakMode.SINGLE_ITEM,
                        isRadio = true,
                    ) {
                        selectSpeakModeFromEdge(SpeakMode.SINGLE_ITEM, R.string.speak_mode_single)
                    },
                    EdgeLeafSpec(
                        id = "speak_mode_sender",
                        label = getString(R.string.speak_mode_sender_short),
                        iconRes = R.drawable.ic_mode_sender,
                        active = speakMode == SpeakMode.SAME_SENDER,
                        isRadio = true,
                    ) {
                        selectSpeakModeFromEdge(SpeakMode.SAME_SENDER, R.string.speak_mode_sender)
                    },
                    EdgeLeafSpec(
                        id = "speak_mode_end",
                        label = getString(R.string.speak_mode_end_short),
                        iconRes = R.drawable.ic_mode_end,
                        active = speakMode == SpeakMode.TO_END,
                        isRadio = true,
                    ) {
                        selectSpeakModeFromEdge(SpeakMode.TO_END, R.string.speak_mode_end)
                    },
                ),
            ),
            // Bottom static node: System tools
            EdgeBranchSpec(
                id = EdgeBranchId.SYSTEM,
                label = getString(R.string.edge_branch_system),
                iconRes = R.drawable.ic_system_tools,
                activeCount = systemTools.count { prefs.getBoolean(enabledKey(it), false) },
                children = systemTools.map(::toolLeaf),
            ),
        )
    }

    private var edgeTreeCachedAiOnly = true

    private fun buildAiModelBranch(): EdgeBranchSpec {
        // Opening the tree uses the last known snapshot so the menu appears without copying the
        // foreground window accessibility tree; the refresh pass fills in fresh AI state.
        val snap = if (edgeTreeCachedAiOnly) AiModelBridge.cachedTreeSnapshot() else AiModelBridge.currentTreeSnapshot(this)
        if (snap == null) {
            return EdgeBranchSpec(
                id = EdgeBranchId.AI_MODEL,
                label = getString(R.string.edge_branch_ai_model),
                iconRes = R.drawable.ic_ai_model,
                activeCount = 0,
                directActive = false,
                accentColor = 0xFF2B6CB0.toInt(),
                directAction = {
                    Toast.makeText(this, R.string.ai_model_unsupported_app, Toast.LENGTH_SHORT).show()
                },
                children = emptyList(),
            )
        }
        val availableModels = snap.catalog.models.filter { !it.locked }
        val modelLeaves = availableModels.map { modelOpt ->
            val levels = if (modelOpt.supportsThinking) {
                modelOpt.thinkingLevels.ifEmpty { snap.catalog.thinkingLevels }
            } else {
                emptyList()
            }
            val isCurrentModel = AiModelParsing.modelMatches(snap.currentState?.model, modelOpt.displayName)
            val thinkingChildren = levels.map { level ->
                val isCurrentLevel = isCurrentModel && AiModelParsing.thinkingMatches(snap.currentState?.thinking, level)
                EdgeLeafSpec(
                    id = "ai_think_${modelOpt.displayName}_$level",
                    label = level,
                    iconRes = 0,
                    active = isCurrentLevel,
                    isRadio = true,
                ) {
                    AiModelBridge.selectFromEdgeTree(
                        this,
                        snap.surface,
                        AiSelectionTarget(modelOpt.displayName, level),
                    )
                }
            }
            val fallbackThink = levels.firstOrNull { AiModelParsing.thinkingMatches(it, snap.defaultTarget.thinking) }
                ?: levels.lastOrNull()
                ?: snap.defaultTarget.thinking
            val shortLabel = modelOpt.displayName.removePrefix("Gemini ").ifBlank { modelOpt.displayName }
            EdgeLeafSpec(
                id = "ai_model_${modelOpt.displayName}",
                label = shortLabel,
                iconRes = R.drawable.ic_ai_model,
                active = isCurrentModel,
                isRadio = levels.isEmpty(),
                children = thinkingChildren,
            ) {
                AiModelBridge.selectFromEdgeTree(
                    this,
                    snap.surface,
                    AiSelectionTarget(modelOpt.displayName, fallbackThink),
                )
            }
        }
        return EdgeBranchSpec(
            id = EdgeBranchId.AI_MODEL,
            label = getString(R.string.edge_branch_ai_model),
            iconRes = R.drawable.ic_ai_model,
            activeCount = 0,
            directActive = true,
            accentColor = 0xFF2B6CB0.toInt(),
            directAction = null,
            invokeDirectOnStickyTap = false,
            children = modelLeaves,
        )
    }

    private fun launchQuickJournal() {
        val intent = Intent().apply {
            component = ComponentName(LARKBRIDGE_JOURNAL_PACKAGE, LARKBRIDGE_QUICK_JOURNAL_ACTIVITY)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.edge_journal_not_installed, Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            Toast.makeText(this, R.string.edge_journal_not_installed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun selectSpeakModeFromEdge(mode: SpeakMode, labelRes: Int) {
        ToolSettings.setSpeakMode(this, mode)
        if (!ToolSettings.prefs(this).getBoolean(KEY_SPEAK_ENABLED, false)) {
            toggleTool(WIDGET_SPEAK)
            syncTools()
        }
        Toast.makeText(this, labelRes, Toast.LENGTH_SHORT).show()
    }

    private fun applyAppearance(view: View, layout: WindowManager.LayoutParams, tool: String, attached: Boolean = true) {
        val size = dp(ToolSettings.size(this, tool))
        val color = ToolSettings.color(this, tool)
        layout.width = size
        layout.height = size
        val defaultPos = when (tool) {
            WIDGET_ROTATE -> OverlayDefaults.ROTATE
            WIDGET_MASTER -> OverlayDefaults.MASTER
            else -> OverlayDefaults.PLAY
        }
        if (attached) {
            OverlayWindowHelper.place(this, tool, windowManager, layout, size, size, defaultPos)
        } else {
            OverlayWindowHelper.clamp(windowManager, layout, size, size)
        }
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setStroke(dp(2), Color.WHITE)
        }
        view.findViewById<ImageView>(R.id.icon).apply {
            layoutParams = layoutParams.apply { width = size / 2; height = size / 2 }
            setColorFilter(if (Color.luminance(color) > 0.4f) Color.BLACK else Color.WHITE)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        if (attached) windowManager.updateViewLayout(view, layout)
    }

    private fun onRotateBubbleTouch(view: View, event: MotionEvent): Boolean {
        val params = rotateParams ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = false
                suppressClick = false
                downRawX = event.rawX
                downRawY = event.rawY
                startX = params.x
                startY = params.y
                mainHandler.postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - downRawX).roundToInt()
                val dy = (event.rawY - downRawY).roundToInt()
                val slop = ViewConfiguration.get(this).scaledTouchSlop
                if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                    dragging = true
                    mainHandler.removeCallbacks(longPressRunnable)
                }
                if (dragging) {
                    params.x = startX + dx
                    params.y = startY + dy
                    OverlayWindowHelper.clamp(windowManager, params, params.width, params.height)
                    windowManager.updateViewLayout(view, params)
                }
            }
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (dragging) {
                    OverlayWindowHelper.save(
                        this,
                        WIDGET_ROTATE,
                        windowManager,
                        params.x,
                        params.y,
                        params.width,
                        params.height,
                    )
                } else if (!suppressClick) {
                    pulse(view)
                    if (!Settings.System.canWrite(this)) {
                        Toast.makeText(this, R.string.rotation_permission_needed, Toast.LENGTH_SHORT).show()
                    } else {
                        val enabled = Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
                        Settings.System.putInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, if (enabled) 0 else 1)
                        Toast.makeText(this, if (enabled) R.string.auto_rotate_off else R.string.auto_rotate_on, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> mainHandler.removeCallbacks(longPressRunnable)
        }
        return true
    }

    private fun removeRotateBubble() {
        rotateBubble?.let { view ->
            try { windowManager.removeView(view) } catch (_: RuntimeException) { }
        }
        rotateBubble = null
        rotateParams = null
    }

    private fun placeBubble(size: Int) {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val hasLegacy = prefs.contains(KEY_X) || prefs.contains(KEY_Y)
        OverlayWindowHelper.place(
            this,
            WIDGET_PLAY,
            windowManager,
            params,
            size,
            size,
            OverlayDefaults.PLAY,
            hasLegacy = hasLegacy,
            legacyX = prefs.getInt(KEY_X, 0),
            legacyY = prefs.getInt(KEY_Y, 0),
        )
    }

    private fun onBubbleTouch(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = false
                suppressClick = false
                downRawX = event.rawX
                downRawY = event.rawY
                startX = params.x
                startY = params.y
                mainHandler.postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - downRawX).roundToInt()
                val dy = (event.rawY - downRawY).roundToInt()
                val slop = ViewConfiguration.get(this).scaledTouchSlop
                if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                    dragging = true
                    mainHandler.removeCallbacks(longPressRunnable)
                }
                if (dragging) {
                    params.x = startX + dx
                    params.y = startY + dy
                    OverlayWindowHelper.clamp(windowManager, params, params.width, params.height)
                    windowManager.updateViewLayout(view, params)
                }
            }
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (dragging) {
                    savePosition()
                } else if (bubble != null && !suppressClick) {
                    pulse(view)
                    val sent = MediaToggle.toggle(this)
                    if (!sent) {
                        Toast.makeText(this, R.string.nothing_playing, Toast.LENGTH_SHORT).show()
                    }
                    mainHandler.postDelayed({ refreshIcon() }, 350)
                }
            }
            MotionEvent.ACTION_CANCEL -> mainHandler.removeCallbacks(longPressRunnable)
        }
        return true
    }

    private fun watchSessions() {
        val manager = MediaToggle.sessionManager(this) ?: return
        if (sessionsListener == null) {
            val listener = MediaSessionManager.OnActiveSessionsChangedListener {
                bindControllers(it.orEmpty())
            }
            try {
                manager.addOnActiveSessionsChangedListener(
                    listener,
                    MediaToggle.listenerComponent(this),
                    mainHandler,
                )
                sessionsListener = listener
            } catch (error: SecurityException) {
                Log.w(TAG, "Cannot watch media sessions yet", error)
            }
        }
        bindControllers(MediaToggle.activeSessions(this))
    }

    private fun bindControllers(sessions: List<MediaController>) {
        clearControllerCallbacks()
        val callback = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                refreshIcon()
            }
        }
        sessions.forEach { controller ->
            controller.registerCallback(callback, mainHandler)
            controllerCallbacks.add(controller to callback)
        }
        refreshIcon()
    }

    private fun clearControllerCallbacks() {
        controllerCallbacks.forEach { (controller, callback) ->
            try {
                controller.unregisterCallback(callback)
            } catch (_: RuntimeException) {
            }
        }
        controllerCallbacks.clear()
    }

    private fun refreshIcon() {
        val playing = MediaToggle.isPlaying(this)
        iconView?.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        bubble?.contentDescription = getString(
            if (playing) R.string.pause_media else R.string.play_media,
        )
    }

    private fun savePosition() {
        OverlayWindowHelper.save(
            this,
            WIDGET_PLAY,
            windowManager,
            params.x,
            params.y,
            params.width,
            params.height,
        )
    }

    private fun removeBubble() {
        mainHandler.removeCallbacks(playbackRefresh)
        bubble?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: RuntimeException) {
            }
        }
        bubble = null
        iconView = null
    }

    private fun pulse(view: View) {
        view.animate().scaleX(0.88f).scaleY(0.88f).setDuration(70).withEndAction {
            view.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
        }.start()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        private const val TAG = "FloatPlay"
        private const val CHANNEL_ID = "floatplay_overlay"
        private const val NOTIFICATION_ID = 7
        const val PREFS = "floatplay"
        const val WIDGET_PLAY = "play"
        const val WIDGET_ROTATE = "rotate"
        const val WIDGET_BRIGHTNESS = "brightness"
        const val WIDGET_TABS = "tabs"
        const val WIDGET_PHOTOS = "photos"
        const val WIDGET_MACROS = "macros"
        const val WIDGET_SNIPPETS = "snippets"
        const val WIDGET_SPEAK = "speak"
        /** The radial switcher for all tools; not itself one of [ToolSettings.tools]. */
        const val WIDGET_MASTER = "master"
        const val WIDGET_EDGE_TREE = "edge_tree"
        const val KEY_MASTER_ENABLED = "master_widget_enabled"
        /** Whether the wheel bubble is on screen right now; one home-widget tap flips it. */
        const val KEY_MASTER_SHOWN = "master_widget_shown"
        const val KEY_EDGE_TREE_ENABLED = "edge_tree_enabled"
        const val KEY_PLAY_ENABLED = "play_widget_enabled"
        const val KEY_ROTATE_ENABLED = "rotate_widget_enabled"
        const val KEY_BRIGHTNESS_ENABLED = "brightness_widget_enabled"
        const val KEY_TABS_ENABLED = "tabs_widget_enabled"
        const val KEY_PHOTOS_ENABLED = "photos_widget_enabled"
        const val KEY_MACROS_ENABLED = "macros_widget_enabled"
        const val KEY_SNIPPETS_ENABLED = "snippets_widget_enabled"
        const val KEY_SPEAK_ENABLED = "speak_widget_enabled"
        private const val KEY_X = "bubble_x"
        private const val KEY_Y = "bubble_y"
        private const val KEY_ROTATE_X = "rotate_bubble_x"
        private const val KEY_ROTATE_Y = "rotate_bubble_y"
        private const val KEY_MASTER_X = "master_bubble_x"
        private const val KEY_MASTER_Y = "master_bubble_y"
        const val ACTION_WIDGET_TAP = "com.floatplay.overlay.HOME_WIDGET_TAP"
        const val ACTION_STOP = "com.floatplay.overlay.STOP"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            context.startForegroundService(Intent(context, OverlayService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
        }

        fun clearEnabled(context: Context) {
            val editor = ToolSettings.prefs(context).edit()
            ToolSettings.tools.forEach { editor.putBoolean(enabledKey(it), false) }
            // Hide-all hides the wheel bubble too; the option stays on, so one widget tap restores it.
            editor.putBoolean(KEY_MASTER_SHOWN, false)
            editor.apply()
        }

        fun usesMacroAccess(widget: String) =
            widget == WIDGET_MACROS || widget == WIDGET_SNIPPETS || widget == WIDGET_SPEAK

        fun enabledKey(widget: String): String = when (widget) {
            WIDGET_PLAY -> KEY_PLAY_ENABLED
            WIDGET_ROTATE -> KEY_ROTATE_ENABLED
            WIDGET_BRIGHTNESS -> KEY_BRIGHTNESS_ENABLED
            WIDGET_TABS -> KEY_TABS_ENABLED
            WIDGET_PHOTOS -> KEY_PHOTOS_ENABLED
            WIDGET_MACROS -> KEY_MACROS_ENABLED
            WIDGET_SNIPPETS -> KEY_SNIPPETS_ENABLED
            WIDGET_SPEAK -> KEY_SPEAK_ENABLED
            else -> error("Unknown widget: $widget")
        }

        fun masterEnabled(context: Context) = ToolSettings.prefs(context).getBoolean(KEY_MASTER_ENABLED, true)

        fun edgeTreeEnabled(context: Context) =
            ToolSettings.prefs(context).getBoolean(KEY_EDGE_TREE_ENABLED, false)

        /** The service runs while any tool, the edge handle, or the master wheel bubble should be on screen. */
        fun masterShown(context: Context) =
            masterEnabled(context) && ToolSettings.prefs(context).getBoolean(KEY_MASTER_SHOWN, true)

        fun shouldRun(context: Context) = edgeTreeEnabled(context) || masterShown(context) || anyWidgetEnabled(context)

        fun toolName(widget: String): Int = when (widget) {
            WIDGET_PLAY -> R.string.play_widget_title
            WIDGET_ROTATE -> R.string.master_rotate_name
            WIDGET_BRIGHTNESS -> R.string.brightness_widget_title
            WIDGET_TABS -> R.string.tabs_widget_title
            WIDGET_PHOTOS -> R.string.photos_widget_title
            WIDGET_MACROS -> R.string.macros_widget_title
            WIDGET_SNIPPETS -> R.string.snippets_widget_title
            WIDGET_SPEAK -> R.string.speak_widget_title
            else -> error("Unknown widget: $widget")
        }

        fun toolIcon(widget: String): Int = when (widget) {
            WIDGET_PLAY -> R.drawable.ic_play
            WIDGET_ROTATE -> R.drawable.ic_rotate
            WIDGET_BRIGHTNESS -> R.drawable.ic_brightness
            WIDGET_TABS -> R.drawable.ic_close_tab
            WIDGET_PHOTOS -> R.drawable.ic_crop
            WIDGET_MACROS -> R.drawable.ic_macro
            WIDGET_SNIPPETS -> R.drawable.ic_snippets
            WIDGET_SPEAK -> R.drawable.ic_speak
            else -> 0
        }

        fun anyWidgetEnabled(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return ToolSettings.tools.any { prefs.getBoolean(enabledKey(it), false) }
        }

        private const val LARKBRIDGE_JOURNAL_PACKAGE = "dev.larkbridge.journal"
        private const val LARKBRIDGE_QUICK_JOURNAL_ACTIVITY = "dev.larkbridge.journal.QuickJournalActivity"
    }
}
