package com.floatplay.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Zero-delay movable bezel handle (default lower-left) that expands horizontally into a
 * 2-level tree with 4 static Level-1 branches (Journal, UI/UX tools, Hover speak, System tools).
 *
 * - Slide inward immediately (0 ms delay) → drag through Zone 1 → Zone 2 and release to toggle.
 * - Quick tap → opens sticky multi-toggle mode (tap outside to close).
 * - Hold still (~350 ms) → drag to reposition vertically or snap between left & right edges.
 */
internal class EdgeTreeOverlay(
    private val context: Context,
    private val manager: WindowManager,
    private val buildBranches: () -> List<EdgeBranchSpec>,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var handleHost: FrameLayout? = null
    private var handlePill: FrameLayout? = null
    private var handleGrip: View? = null
    private var handleParams: WindowManager.LayoutParams? = null

    private var treeLayer: TreeLayer? = null
    private var activeLayout: EdgeTreeLayout? = null
    private var currentBranches: List<EdgeBranchSpec> = emptyList()
    private var activeBranch: EdgeBranchId? = null
    private var activeLeafIndex: Int = -1
    private var inZone2: Boolean = false
    private var stickyMode: Boolean = false

    private val col1Views = mutableListOf<View>()
    private val col2Views = mutableListOf<View>()

    private val accent get() = ToolSettings.edgeTreeColor(context)
    private val accentText get() = if (Color.luminance(accent) > 0.48f) 0xFF10151C.toInt() else Color.WHITE
    private val screen get() = manager.currentWindowMetrics.bounds
    private val safe: Rect
        get() = Rect(screen).apply {
            val insets = manager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            left += insets.left
            right -= insets.right
            top += insets.top
            bottom -= insets.bottom
        }

    fun show() {
        val side = ToolSettings.edgeTreeSide(context)
        val height = dp(ToolSettings.edgeTreeHeight(context))
        val touchWidth = dp(HANDLE_TOUCH_WIDTH_DP)
        val area = safe
        val yRatio = ToolSettings.edgeTreeYRatio(context)
        val x = if (side == EdgeSide.LEFT) area.left else (area.right - touchWidth).coerceAtLeast(area.left)
        val y = (area.top + (area.height() * yRatio).roundToInt() - height / 2)
            .coerceIn(area.top + dp(8), (area.bottom - height - dp(8)).coerceAtLeast(area.top))

        val existing = handleHost
        val existingParams = handleParams
        if (existing != null && existingParams != null) {
            existingParams.width = touchWidth
            existingParams.height = height
            existingParams.x = x
            existingParams.y = y
            styleHandlePill(side, active = false)
            try {
                manager.updateViewLayout(existing, existingParams)
            } catch (_: RuntimeException) {
            }
            return
        }

        val grip = View(context)
        val pill = FrameLayout(context).apply {
            addView(
                grip,
                FrameLayout.LayoutParams(dp(HANDLE_GRIP_WIDTH_DP), -1, Gravity.CENTER).apply {
                    topMargin = dp(HANDLE_GRIP_VERTICAL_MARGIN_DP)
                    bottomMargin = dp(HANDLE_GRIP_VERTICAL_MARGIN_DP)
                },
            )
        }
        val host = FrameLayout(context).apply {
            contentDescription = context.getString(R.string.edge_tree_handle_description)
            addView(pill, FrameLayout.LayoutParams(dp(HANDLE_VISIBLE_WIDTH_DP), -1, pillGravity(side)))
        }
        val params = overlayParams(touchWidth, height, x, y, touchable = true)
        handleHost = host
        handlePill = pill
        handleGrip = grip
        handleParams = params
        styleHandlePill(side, active = false)
        attachHandleTouch(host, params)
        // Override Android's system Back gesture strictly on this slim bezel strip (< 200 dp tall).
        host.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            v.systemGestureExclusionRects = listOf(Rect(0, 0, v.width, v.height))
        }
        try {
            manager.addView(host, params)
        } catch (_: RuntimeException) {
            handleHost = null
            handlePill = null
            handleGrip = null
            handleParams = null
        }
    }

    fun dismissTree() {
        treeLayer?.let { try { manager.removeView(it) } catch (_: RuntimeException) { } }
        treeLayer = null
        activeLayout = null
        currentBranches = emptyList()
        activeBranch = null
        activeLeafIndex = -1
        inZone2 = false
        stickyMode = false
        col1Views.clear()
        col2Views.clear()
        styleHandlePill(ToolSettings.edgeTreeSide(context), active = false)
    }

    fun remove() {
        dismissTree()
        handler.removeCallbacksAndMessages(null)
        handleHost?.let { try { manager.removeView(it) } catch (_: RuntimeException) { } }
        handleHost = null
        handlePill = null
        handleGrip = null
        handleParams = null
    }

    private fun pillGravity(side: EdgeSide): Int =
        if (side == EdgeSide.LEFT) Gravity.START or Gravity.CENTER_VERTICAL
        else Gravity.END or Gravity.CENTER_VERTICAL

    private fun styleHandlePill(side: EdgeSide, active: Boolean, moving: Boolean = false) {
        val pill = handlePill ?: return
        val visibleWidth = dp(if (moving) HANDLE_MOVING_WIDTH_DP else HANDLE_VISIBLE_WIDTH_DP)
        val lp = (pill.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(visibleWidth, -1)
        lp.width = visibleWidth
        lp.height = -1
        lp.gravity = pillGravity(side)
        pill.layoutParams = lp

        val r = dp(HANDLE_CORNER_RADIUS_DP).toFloat()
        val radii = if (side == EdgeSide.LEFT) {
            floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        } else {
            floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        }
        val color = accent
        val isLightAccent = Color.luminance(color) > 0.45f
        val strokeColor = when {
            isLightAccent -> if (active || moving) 0xFF0B1117.toInt() else 0xE60B1117.toInt()
            else -> if (active || moving) Color.WHITE else 0xF2FFFFFF.toInt()
        }
        val strokeWidth = dp(if (moving) 3 else 2).coerceAtLeast(2)
        pill.background = GradientDrawable().apply {
            cornerRadii = radii
            setColor(color)
            setStroke(strokeWidth, strokeColor)
        }
        handleGrip?.background = GradientDrawable().apply {
            cornerRadius = dp(HANDLE_GRIP_WIDTH_DP).toFloat()
            setColor(
                when {
                    isLightAccent -> if (active || moving) 0xFF10151C.toInt() else 0xD910151C.toInt()
                    else -> if (active || moving) Color.WHITE else 0xEBFFFFFF.toInt()
                },
            )
        }
        val idleAlpha = ToolSettings.edgeTreeOpacity(context) / 100f
        pill.alpha = if (active || moving) 1f else idleAlpha
    }

    private fun attachHandleTouch(host: FrameLayout, params: WindowManager.LayoutParams) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var openedByDrag = false
        var moving = false
        val slop = ViewConfiguration.get(context).scaledTouchSlop

        val startMove = Runnable {
            if (openedByDrag) return@Runnable
            moving = true
            host.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            styleHandlePill(ToolSettings.edgeTreeSide(context), active = true, moving = true)
        }

        host.setOnTouchListener { view, event ->
            val currentSide = ToolSettings.edgeTreeSide(context)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    openedByDrag = false
                    moving = false
                    styleHandlePill(currentSide, active = true)
                    handler.removeCallbacks(startMove)
                    handler.postDelayed(startMove, MOVE_HOLD_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    when {
                        moving -> {
                            val bounds = screen
                            params.x = (startX + dx.roundToInt()).coerceIn(0, (bounds.width() - params.width).coerceAtLeast(0))
                            params.y = (startY + dy.roundToInt()).coerceIn(safe.top, (safe.bottom - params.height).coerceAtLeast(safe.top))
                            val previewSide = if (params.x + params.width / 2 < bounds.centerX()) EdgeSide.LEFT else EdgeSide.RIGHT
                            styleHandlePill(previewSide, active = true, moving = true)
                            try {
                                manager.updateViewLayout(view, params)
                            } catch (_: RuntimeException) {
                            }
                        }
                        openedByDrag -> {
                            trackDrag(event.rawX.roundToInt(), event.rawY.roundToInt())
                        }
                        dx * dx + dy * dy > slop * slop -> {
                            handler.removeCallbacks(startMove)
                            openedByDrag = true
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            openTree(sticky = false)
                            trackDrag(event.rawX.roundToInt(), event.rawY.roundToInt())
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(startMove)
                    when {
                        moving -> {
                            val area = safe
                            val newSide = if (params.x + params.width / 2 < screen.centerX()) EdgeSide.LEFT else EdgeSide.RIGHT
                            val centerY = params.y + params.height / 2
                            val ratio = if (area.height() > 0) {
                                ((centerY - area.top).toFloat() / area.height().toFloat()).coerceIn(0.08f, 0.92f)
                            } else ToolSettings.DEFAULT_EDGE_Y_RATIO
                            ToolSettings.setEdgeTreePosition(context, newSide, ratio)
                            view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                            show()
                        }
                        openedByDrag -> {
                            releaseDrag(event.rawX.roundToInt(), event.rawY.roundToInt())
                        }
                        else -> {
                            if (treeLayer != null) dismissTree()
                            else {
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                openTree(sticky = true)
                            }
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(startMove)
                    if (moving) show()
                    if (openedByDrag) dismissTree()
                    else styleHandlePill(currentSide, active = false)
                }
            }
            true
        }
    }

    private fun openTree(sticky: Boolean) {
        dismissTree()
        stickyMode = sticky
        val host = handleHost ?: return
        val xy = IntArray(2).also(host::getLocationOnScreen)
        val side = ToolSettings.edgeTreeSide(context)
        val rootX = if (side == EdgeSide.LEFT) xy[0] + dp(HANDLE_VISIBLE_WIDTH_DP) else xy[0] + host.width - dp(HANDLE_VISIBLE_WIDTH_DP)
        val rootY = xy[1] + host.height / 2

        currentBranches = buildBranches()
        val area = safe
        val layout = EdgeTreeLayout(
            rootX = rootX,
            rootY = rootY,
            side = side,
            safe = EdgeRect.fromRect(area),
            branches = currentBranches,
            metrics = buildMetrics(),
        )
        activeLayout = layout
        // In sticky mode, pre-open the middle Hover speak branch so Column 2 is immediately visible.
        activeBranch = if (sticky) EdgeBranchId.HOVER_SPEAK else null
        activeLeafIndex = -1
        inZone2 = false

        val layer = TreeLayer(context).apply {
            setBackgroundColor(if (sticky) 0x2E000000 else 0x3A000000)
            alpha = 0f
            setOnClickListener { dismissTree() }
        }
        treeLayer = layer
        val params = WindowManager.LayoutParams(
            -1,
            -1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            setFitInsetsTypes(0)
        }
        try {
            manager.addView(layer, params)
        } catch (_: RuntimeException) {
            treeLayer = null
            return
        }
        layer.animate().alpha(1f).setDuration(90).start()
        layer.post {
            if (treeLayer === layer) {
                populateColumn1(layer, layout, animate = true)
                activeBranch?.let { populateColumn2(layer, layout, it, animate = true) }
                layer.invalidate()
            }
        }
    }

    private fun trackDrag(rawX: Int, rawY: Int) {
        val layout = activeLayout ?: return
        val layer = treeLayer ?: return
        val hit = layout.hitTest(rawX, rawY, activeBranch, inZone2)
        val prevBranch = activeBranch
        val prevLeaf = activeLeafIndex

        when (hit) {
            EdgeHit.Cancel -> {
                activeBranch = null
                activeLeafIndex = -1
                inZone2 = false
            }
            is EdgeHit.Branch -> {
                activeBranch = hit.id
                activeLeafIndex = -1
                inZone2 = false
            }
            is EdgeHit.Leaf -> {
                activeBranch = hit.branchId
                activeLeafIndex = hit.leafIndex
                inZone2 = true
            }
            is EdgeHit.Outside -> {
                activeBranch = hit.activeBranch
                activeLeafIndex = -1
            }
        }

        if (activeBranch != prevBranch) {
            layer.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (activeBranch != null) populateColumn2(layer, layout, activeBranch!!, animate = true)
            else clearColumn2(layer)
        } else if (activeLeafIndex != prevLeaf && activeLeafIndex >= 0) {
            layer.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        refreshStyles()
        layer.invalidate()
    }

    private fun releaseDrag(rawX: Int, rawY: Int) {
        trackDrag(rawX, rawY)
        val branch = activeBranch
        val leafIdx = activeLeafIndex
        val branchesSnapshot = currentBranches
        dismissTree()
        if (branch == null) return
        val spec = branchesSnapshot.firstOrNull { it.id == branch } ?: return
        if (leafIdx in spec.children.indices) {
            spec.children[leafIdx].onSelect()
        } else if (!inZone2 && spec.directAction != null) {
            // Releasing directly on a branch with a direct action (Journal or Hover speak) invokes it.
            spec.directAction.invoke()
        }
    }

    private fun refreshStickyState() {
        val layer = treeLayer ?: return
        val oldLayout = activeLayout ?: return
        currentBranches = buildBranches()
        val updatedLayout = EdgeTreeLayout(
            rootX = oldLayout.rootX,
            rootY = oldLayout.rootY,
            side = oldLayout.side,
            safe = oldLayout.safe,
            branches = currentBranches,
            metrics = oldLayout.metrics,
        )
        activeLayout = updatedLayout
        populateColumn1(layer, updatedLayout, animate = false)
        activeBranch?.let { populateColumn2(layer, updatedLayout, it, animate = false) }
        layer.invalidate()
    }

    private fun populateColumn1(layer: TreeLayer, layout: EdgeTreeLayout, animate: Boolean) {
        col1Views.forEach(layer::removeView)
        col1Views.clear()
        val origin = IntArray(2).also(layer::getLocationOnScreen)
        val slideOffset = if (layout.side == EdgeSide.LEFT) -dp(18).toFloat() else dp(18).toFloat()
        val interp = DecelerateInterpolator(2f)

        layout.branches.forEachIndexed { idx, branch ->
            val rect = layout.col1Rects[idx]
            val chip = buildBranchChip(branch)
            chip.setOnClickListener {
                layer.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                if (branch.directAction != null && branch.children.isEmpty()) {
                    dismissTree()
                    branch.directAction.invoke()
                    return@setOnClickListener
                }
                if (branch.directAction != null) {
                    branch.directAction.invoke()
                }
                activeBranch = branch.id
                activeLeafIndex = -1
                if (stickyMode) {
                    refreshStickyState()
                }
            }
            val lp = FrameLayout.LayoutParams(rect.width, rect.height).apply {
                leftMargin = rect.left - origin[0]
                topMargin = rect.top - origin[1]
            }
            layer.addView(chip, lp)
            col1Views.add(chip)
            if (animate) {
                chip.translationX = slideOffset
                chip.alpha = 0f
                chip.animate().translationX(0f).alpha(1f)
                    .setDuration(95).setStartDelay(idx * 15L).setInterpolator(interp).start()
            }
        }
        refreshStyles()
    }

    private fun populateColumn2(layer: TreeLayer, layout: EdgeTreeLayout, branchId: EdgeBranchId, animate: Boolean) {
        clearColumn2(layer)
        val branch = layout.branches.firstOrNull { it.id == branchId } ?: return
        val rects = layout.col2RectsFor(branchId)
        val origin = IntArray(2).also(layer::getLocationOnScreen)
        val slideOffset = if (layout.side == EdgeSide.LEFT) -dp(16).toFloat() else dp(16).toFloat()
        val interp = DecelerateInterpolator(2f)

        branch.children.forEachIndexed { idx, leaf ->
            val rect = rects[idx]
            val chip = buildLeafChip(leaf)
            chip.setOnClickListener {
                layer.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                leaf.onSelect()
                if (stickyMode) refreshStickyState() else dismissTree()
            }
            val lp = FrameLayout.LayoutParams(rect.width, rect.height).apply {
                leftMargin = rect.left - origin[0]
                topMargin = rect.top - origin[1]
            }
            layer.addView(chip, lp)
            col2Views.add(chip)
            if (animate) {
                chip.translationX = slideOffset
                chip.alpha = 0f
                chip.animate().translationX(0f).alpha(1f)
                    .setDuration(85).setStartDelay(idx * 10L).setInterpolator(interp).start()
            }
        }
        refreshStyles()
    }

    private fun clearColumn2(layer: TreeLayer) {
        col2Views.forEach(layer::removeView)
        col2Views.clear()
    }

    private fun buildBranchChip(branch: EdgeBranchSpec): FrameLayout = FrameLayout(context).apply {
        outlineProvider = ViewOutlineProvider.BACKGROUND
        elevation = dp(5).toFloat()
        isClickable = true
        contentDescription = branch.label

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(6), dp(4), dp(5))
        }
        val icon = ImageView(context).apply {
            tag = "icon"
            setImageResource(branch.iconRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val title = TextView(context).apply {
            tag = "title"
            text = branch.label
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        content.addView(icon, LinearLayout.LayoutParams(dp(22), dp(22)).apply { bottomMargin = dp(3) })
        content.addView(title, LinearLayout.LayoutParams(-1, -2))
        addView(content, FrameLayout.LayoutParams(-1, -1))

        val dot = View(context).apply { tag = "dot" }
        addView(
            dot,
            FrameLayout.LayoutParams(dp(7), dp(7), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(6)
                marginEnd = dp(6)
            },
        )
    }

    private fun buildLeafChip(leaf: EdgeLeafSpec): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), 0, dp(9), 0)
        outlineProvider = ViewOutlineProvider.BACKGROUND
        elevation = dp(4).toFloat()
        isClickable = true
        contentDescription = leaf.label

        val icon = ImageView(context).apply {
            setImageResource(leaf.iconRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val title = TextView(context).apply {
            text = leaf.label
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        val indicator: View = if (leaf.isRadio) {
            TextView(context).apply {
                tag = "radio"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                includeFontPadding = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        } else {
            View(context).apply { tag = "dot" }
        }
        addView(icon, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(7) })
        addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        if (leaf.isRadio) {
            addView(indicator, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(4) })
        } else {
            addView(indicator, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginStart = dp(6) })
        }
    }

    private fun refreshStyles() {
        val layout = activeLayout ?: return
        val accentColor = accent
        val stroke = dp(1).coerceAtLeast(1)

        col1Views.forEachIndexed { idx, view ->
            val tile = view as? FrameLayout ?: return@forEachIndexed
            val branch = layout.branches.getOrNull(idx) ?: return@forEachIndexed
            val selected = branch.id == activeBranch
            val isDirectOn = branch.directActive == true
            val hasAnyActive = isDirectOn || branch.activeCount > 0

            val fill = when {
                selected -> accentColor
                isDirectOn && branch.accentColor != 0 -> branch.accentColor
                else -> 0xFA17202A.toInt()
            }
            val fg = if (Color.luminance(fill) > 0.45f) 0xFF10151C.toInt() else Color.WHITE
            tile.background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(fill)
                setStroke(
                    if (selected) dp(2) else stroke,
                    if (selected) Color.WHITE else if (hasAnyActive) 0x996EDAE5.toInt() else 0x33FFFFFF,
                )
            }
            tile.findViewWithTag<ImageView>("icon")?.setColorFilter(fg)
            tile.findViewWithTag<TextView>("title")?.setTextColor(fg)
            val dot = tile.findViewWithTag<View>("dot")
            if (dot != null) {
                dot.visibility = if (hasAnyActive) View.VISIBLE else View.INVISIBLE
                dot.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xFF4ADE80.toInt())
                }
            }
            tile.scaleX = if (selected) 1.05f else 1f
            tile.scaleY = if (selected) 1.05f else 1f
        }

        val currentBranchSpec = activeBranch?.let { id -> layout.branches.firstOrNull { it.id == id } }
        col2Views.forEachIndexed { idx, view ->
            val row = view as? LinearLayout ?: return@forEachIndexed
            val leaf = currentBranchSpec?.children?.getOrNull(idx) ?: return@forEachIndexed
            val selected = inZone2 && idx == activeLeafIndex

            val fill = when {
                selected -> accentColor
                leaf.active && leaf.accentColor != 0 -> leaf.accentColor
                leaf.active -> 0xFA1F3645.toInt()
                else -> 0xFA151E27.toInt()
            }
            val fg = if (Color.luminance(fill) > 0.45f) 0xFF10151C.toInt() else Color.WHITE
            row.background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(fill)
                setStroke(
                    if (selected) dp(2) else stroke,
                    if (selected) Color.WHITE else if (leaf.active) 0xAA6EDAE5.toInt() else 0x2EFFFFFF,
                )
            }
            (row.getChildAt(0) as? ImageView)?.setColorFilter(fg)
            (row.getChildAt(1) as? TextView)?.setTextColor(fg)
            val indicator = row.getChildAt(2)
            if (leaf.isRadio && indicator is TextView) {
                indicator.text = if (leaf.active) "✓" else ""
                indicator.setTextColor(if (selected) fg else 0xFF6EDAE5.toInt())
            } else {
                indicator.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    if (leaf.active) {
                        setColor(0xFF4ADE80.toInt())
                    } else {
                        setColor(Color.TRANSPARENT)
                        setStroke(dp(1).coerceAtLeast(1), 0x66FFFFFF)
                    }
                }
            }
            row.scaleX = if (selected) 1.04f else 1f
            row.scaleY = if (selected) 1.04f else 1f
        }
    }

    private fun buildMetrics(): EdgeTreeMetrics = EdgeTreeMetrics.defaults(::dp)

    private fun overlayParams(width: Int, height: Int, x: Int, y: Int, touchable: Boolean) =
        WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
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

    /** Full-screen tree canvas that draws smooth cubic Bézier links behind Column 1 & Column 2 chips. */
    private inner class TreeLayer(context: Context) : FrameLayout(context) {
        private val origin = IntArray(2)
        private val linkPath = Path()
        private val mutedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * context.resources.displayMetrics.density
            strokeCap = Paint.Cap.ROUND
            color = 0x4DFFFFFF
        }
        private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.8f * context.resources.displayMetrics.density
            strokeCap = Paint.Cap.ROUND
        }

        init {
            setWillNotDraw(false)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val layout = activeLayout ?: return
            getLocationOnScreen(origin)
            val ox = origin[0].toFloat()
            val oy = origin[1].toFloat()
            activePaint.color = accent

            val rootX = layout.rootX - ox
            val rootY = layout.rootY - oy

            // Draw Root → Column 1 horizontal Bézier tree links.
            layout.branches.forEachIndexed { idx, branch ->
                val rect = layout.col1Rects[idx]
                val endX = (if (layout.side == EdgeSide.LEFT) rect.left else rect.right) - ox
                val endY = rect.centerY - oy
                drawCurve(canvas, rootX, rootY, endX, endY, if (branch.id == activeBranch) activePaint else mutedPaint)
            }

            // Draw active Column 1 parent → Column 2 children Bézier links.
            val selectedBranch = activeBranch ?: return
            val parentRect = layout.branchRect(selectedBranch) ?: return
            val leafRects = layout.col2RectsFor(selectedBranch)
            val startX = (if (layout.side == EdgeSide.LEFT) parentRect.right else parentRect.left) - ox
            val startY = parentRect.centerY - oy
            leafRects.forEachIndexed { idx, rect ->
                val endX = (if (layout.side == EdgeSide.LEFT) rect.left else rect.right) - ox
                val endY = rect.centerY - oy
                val paint = if (inZone2 && idx == activeLeafIndex) activePaint else mutedPaint
                drawCurve(canvas, startX, startY, endX, endY, paint)
            }
        }

        private fun drawCurve(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, paint: Paint) {
            val midX = (x1 + x2) / 2f
            linkPath.reset()
            linkPath.moveTo(x1, y1)
            linkPath.cubicTo(midX, y1, midX, y2, x2, y2)
            canvas.drawPath(linkPath, paint)
        }
    }

    companion object {
        internal const val HANDLE_TOUCH_WIDTH_DP = 36
        internal const val HANDLE_VISIBLE_WIDTH_DP = 12
        internal const val HANDLE_MOVING_WIDTH_DP = 16
        internal const val HANDLE_CORNER_RADIUS_DP = 8
        internal const val HANDLE_GRIP_WIDTH_DP = 2
        internal const val HANDLE_GRIP_VERTICAL_MARGIN_DP = 16
        internal const val IDLE_ALPHA = ToolSettings.DEFAULT_EDGE_OPACITY / 100f
        private const val MOVE_HOLD_MS = 350L
    }
}
