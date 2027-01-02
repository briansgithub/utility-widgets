package com.floatplay.overlay

import android.graphics.Rect

/** Which vertical screen bezel the edge handle is docked to. */
enum class EdgeSide(val prefValue: String) {
    LEFT("left"),
    RIGHT("right");

    companion object {
        fun fromPref(raw: String?): EdgeSide =
            entries.firstOrNull { it.prefValue == raw } ?: LEFT
    }
}

/** Static top-to-bottom Level-1 branches of the horizontal edge tree. */
enum class EdgeBranchId {
    JOURNAL,
    UI_UX,
    AI_MODEL,
    SYSTEM,
    HOVER_SPEAK,
}

/** Pure-Kotlin rectangle for JVM-testable overlay geometry. */
data class EdgeRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val isEmpty: Boolean get() = right <= left || bottom <= top

    fun contains(x: Int, y: Int): Boolean = !isEmpty && x in left until right && y in top until bottom
    fun intersects(other: EdgeRect): Boolean =
        !isEmpty && !other.isEmpty && left < other.right && right > other.left && top < other.bottom && bottom > other.top

    fun toRect(): Rect = Rect(left, top, right, bottom)

    companion object {
        fun fromRect(rect: Rect): EdgeRect = EdgeRect(rect.left, rect.top, rect.right, rect.bottom)
    }
}

/** Level-2 (or Level-3) leaf node specification inside a branch or parent leaf. */
data class EdgeLeafSpec(
    val id: String,
    val label: String,
    val iconRes: Int,
    val active: Boolean,
    val accentColor: Int = 0,
    val isRadio: Boolean = false,
    val children: List<EdgeLeafSpec> = emptyList(),
    val onSelect: () -> Unit,
)

/** Level-1 branch node specification. */
data class EdgeBranchSpec(
    val id: EdgeBranchId,
    val label: String,
    val iconRes: Int,
    val activeCount: Int,
    val directActive: Boolean? = null,
    val accentColor: Int = 0,
    val directAction: (() -> Unit)? = null,
    val invokeDirectOnStickyTap: Boolean = true,
    val children: List<EdgeLeafSpec>,
)

/** Layout dimensions in pixels for [EdgeTreeLayout]. */
data class EdgeTreeMetrics(
    val pad: Int,
    val deadZoneWidth: Int,
    val col1Gap: Int,
    val col1Width: Int,
    val col1Height: Int,
    val col1Spacing: Int,
    val col2Gap: Int,
    val col2Width: Int,
    val col2Height: Int,
    val col2Spacing: Int,
    val zoneHysteresis: Int,
    val verticalOvershoot: Int,
    val col3Gap: Int = (col2Gap * 2 / 3).coerceAtLeast(10),
    val col3Width: Int = (col2Width * 2 / 3).coerceAtLeast(88),
    val col3Height: Int = col2Height,
    val col3Spacing: Int = col2Spacing,
) {
    companion object {
        const val DEAD_ZONE_WIDTH_DP = 24
        const val COL1_WIDTH_DP = 68
        /** Previous 24 dp edge buffer plus exactly one Level-1 child node width (68 dp). */
        const val COL1_GAP_DP = DEAD_ZONE_WIDTH_DP + COL1_WIDTH_DP
        const val COL2_HEIGHT_DP = 56
        const val COL3_GAP_DP = 12
        const val COL3_WIDTH_DP = 96
        const val COL3_HEIGHT_DP = 48

        fun defaults(dp: (Int) -> Int): EdgeTreeMetrics = EdgeTreeMetrics(
            pad = dp(10),
            deadZoneWidth = dp(DEAD_ZONE_WIDTH_DP),
            col1Gap = dp(COL1_GAP_DP),
            col1Width = dp(COL1_WIDTH_DP),
            col1Height = dp(58),
            col1Spacing = dp(10),
            col2Gap = dp(18),
            col2Width = dp(144),
            col2Height = dp(COL2_HEIGHT_DP),
            col2Spacing = dp(8),
            zoneHysteresis = dp(10),
            verticalOvershoot = dp(28),
            col3Gap = dp(COL3_GAP_DP),
            col3Width = dp(COL3_WIDTH_DP),
            col3Height = dp(COL3_HEIGHT_DP),
            col3Spacing = dp(8),
        )
    }
}

/** Result of corridor-locked hit-testing during an edge swipe. */
sealed class EdgeHit {
    data object Cancel : EdgeHit()
    data class Branch(val id: EdgeBranchId) : EdgeHit()
    data class Leaf(val branchId: EdgeBranchId, val leafIndex: Int) : EdgeHit()
    data class Grandchild(val branchId: EdgeBranchId, val leafIndex: Int, val childIndex: Int) : EdgeHit()
    data class Outside(val activeBranch: EdgeBranchId?, val activeLeafIndex: Int = -1) : EdgeHit()
}

/**
 * Pure geometry and corridor hit-testing solver for the 2-level horizontal edge tree.
 *
 * Level 1 is always statically ordered top-to-bottom: [EdgeBranchId.JOURNAL],
 * [EdgeBranchId.UI_UX], [EdgeBranchId.AI_MODEL], [EdgeBranchId.SYSTEM], [EdgeBranchId.HOVER_SPEAK].
 */
class EdgeTreeLayout(
    val rootX: Int,
    val rootY: Int,
    val side: EdgeSide,
    val safe: EdgeRect,
    val branches: List<EdgeBranchSpec>,
    val metrics: EdgeTreeMetrics,
) {
    val col1Rects: List<EdgeRect>
    val col1FarInward: Int
    val effectiveCol2Gap: Int
    val effectiveCol2Width: Int

    init {
        val availWidth = (safe.width - metrics.pad).coerceAtLeast(120)
        val desiredTotal = metrics.col1Gap + metrics.col1Width + metrics.col2Gap + metrics.col2Width
        val scale = if (desiredTotal > availWidth) availWidth.toFloat() / desiredTotal.toFloat() else 1f
        val col1Gap = (metrics.col1Gap * scale).toInt().coerceAtLeast(metrics.deadZoneWidth)
        val col1Width = (metrics.col1Width * scale).toInt().coerceAtLeast(80)
        effectiveCol2Gap = (metrics.col2Gap * scale).toInt().coerceAtLeast(12)
        effectiveCol2Width = (metrics.col2Width * scale).toInt().coerceAtLeast(96)

        val count = branches.size
        val totalHeight = count * metrics.col1Height + (count - 1).coerceAtLeast(0) * metrics.col1Spacing
        val minTop = safe.top + metrics.pad
        val maxTop = (safe.bottom - metrics.pad - totalHeight).coerceAtLeast(minTop)
        val startTop = (rootY - totalHeight / 2).coerceIn(minTop, maxTop)

        val col1Left = when (side) {
            EdgeSide.LEFT -> safe.left + col1Gap
            EdgeSide.RIGHT -> safe.right - col1Gap - col1Width
        }
        col1Rects = List(count) { i ->
            val top = startTop + i * (metrics.col1Height + metrics.col1Spacing)
            EdgeRect(col1Left, top, col1Left + col1Width, top + metrics.col1Height)
        }
        col1FarInward = col1Gap + col1Width
    }

    fun branchIndex(id: EdgeBranchId): Int = branches.indexOfFirst { it.id == id }

    fun branchRect(id: EdgeBranchId): EdgeRect? {
        val idx = branchIndex(id)
        return col1Rects.getOrNull(idx)
    }

    /** Computes Column 2 leaf rects horizontally adjacent to [branchId], clamped inside [safe]. */
    fun col2RectsFor(branchId: EdgeBranchId): List<EdgeRect> {
        val idx = branchIndex(branchId)
        if (idx !in branches.indices) return emptyList()
        val children = branches[idx].children
        if (children.isEmpty()) return emptyList()

        val parentRect = col1Rects[idx]
        val hasCol3 = children.any { it.children.isNotEmpty() }
        val (gap2, width2, _, _) = col23Metrics(hasCol3)
        val (rowHeight, rowSpacing) = fitVerticalMetrics(children.size, metrics.col2Height, metrics.col2Spacing)

        val totalHeight = children.size * rowHeight + (children.size - 1).coerceAtLeast(0) * rowSpacing
        val minTop = safe.top + metrics.pad
        val maxTop = (safe.bottom - metrics.pad - totalHeight).coerceAtLeast(minTop)
        val startTop = (parentRect.centerY - totalHeight / 2).coerceIn(minTop, maxTop)

        val col2Left = when (side) {
            EdgeSide.LEFT -> parentRect.right + gap2
            EdgeSide.RIGHT -> parentRect.left - gap2 - width2
        }
        return List(children.size) { i ->
            val top = startTop + i * (rowHeight + rowSpacing)
            EdgeRect(col2Left, top, col2Left + width2, top + rowHeight)
        }
    }

    /** Computes Column 3 grandchild rects horizontally adjacent to leaf [leafIndex] of [branchId]. */
    fun col3RectsFor(branchId: EdgeBranchId, leafIndex: Int): List<EdgeRect> {
        val idx = branchIndex(branchId)
        if (idx !in branches.indices) return emptyList()
        val leaf = branches[idx].children.getOrNull(leafIndex) ?: return emptyList()
        val grandchildren = leaf.children
        if (grandchildren.isEmpty()) return emptyList()

        val parentRect = col2RectsFor(branchId).getOrNull(leafIndex) ?: return emptyList()
        val (_, _, gap3, width3) = col23Metrics(hasCol3 = true)
        val (rowHeight, rowSpacing) = fitVerticalMetrics(grandchildren.size, metrics.col3Height, metrics.col3Spacing)

        val totalHeight = grandchildren.size * rowHeight + (grandchildren.size - 1).coerceAtLeast(0) * rowSpacing
        val minTop = safe.top + metrics.pad
        val maxTop = (safe.bottom - metrics.pad - totalHeight).coerceAtLeast(minTop)
        val startTop = (parentRect.centerY - totalHeight / 2).coerceIn(minTop, maxTop)

        val col3Left = when (side) {
            EdgeSide.LEFT -> parentRect.right + gap3
            EdgeSide.RIGHT -> parentRect.left - gap3 - width3
        }
        return List(grandchildren.size) { i ->
            val top = startTop + i * (rowHeight + rowSpacing)
            EdgeRect(col3Left, top, col3Left + width3, top + rowHeight)
        }
    }

    private fun col23Metrics(hasCol3: Boolean): IntArray {
        if (!hasCol3) return intArrayOf(effectiveCol2Gap, effectiveCol2Width, 0, 0)
        val availAfterCol1 = (safe.width - col1FarInward - metrics.pad).coerceAtLeast(160)
        val desired = effectiveCol2Gap + effectiveCol2Width + metrics.col3Gap + metrics.col3Width
        if (desired <= availAfterCol1) {
            return intArrayOf(effectiveCol2Gap, effectiveCol2Width, metrics.col3Gap, metrics.col3Width)
        }
        val scale = availAfterCol1.toFloat() / desired.toFloat()
        val g2 = (effectiveCol2Gap * scale).toInt().coerceAtLeast(8)
        val g3 = (metrics.col3Gap * scale).toInt().coerceAtLeast(8)
        val w3 = (metrics.col3Width * scale).toInt().coerceAtLeast(72)
        val w2 = (availAfterCol1 - g2 - g3 - w3).coerceAtLeast(84)
        return intArrayOf(g2, w2, g3, w3)
    }

    private fun fitVerticalMetrics(count: Int, desiredHeight: Int, desiredSpacing: Int): Pair<Int, Int> {
        val availH = (safe.height - metrics.pad * 2).coerceAtLeast(desiredHeight)
        val desiredTotal = count * desiredHeight + (count - 1).coerceAtLeast(0) * desiredSpacing
        if (desiredTotal <= availH) return desiredHeight to desiredSpacing
        val scale = availH.toFloat() / desiredTotal.toFloat()
        val h = (desiredHeight * scale).toInt().coerceAtLeast(36)
        val s = (desiredSpacing * scale).toInt().coerceAtLeast(4)
        return h to s
    }

    /** Backwards-compatible 2-level corridor hit-test overload. */
    fun hitTest(x: Int, y: Int, activeBranch: EdgeBranchId?, wasInZone2: Boolean): EdgeHit =
        hitTest(x, y, activeBranch, activeLeafIndex = -1, wasInZone2 = wasInZone2, wasInZone3 = false)

    /**
     * 3-level corridor-locked hit-test:
     * - Zone 0 (near edge): [EdgeHit.Cancel]
     * - Zone 1 (Column 1 band): selects Level-1 branch
     * - Zone 2 (Column 2 band): locks [activeBranch] and selects leaf under [y]
     * - Zone 3 (Column 3 band): locks [activeBranch] + [activeLeafIndex] and selects grandchild under [y]
     */
    fun hitTest(
        x: Int,
        y: Int,
        activeBranch: EdgeBranchId?,
        activeLeafIndex: Int,
        wasInZone2: Boolean,
        wasInZone3: Boolean,
    ): EdgeHit {
        if (branches.isEmpty() || col1Rects.isEmpty()) return EdgeHit.Cancel
        val inward = when (side) {
            EdgeSide.LEFT -> x - safe.left
            EdgeSide.RIGHT -> safe.right - x
        }
        if (inward < metrics.deadZoneWidth) return EdgeHit.Cancel

        val branchSpec = activeBranch?.let { id -> branches.firstOrNull { it.id == id } }
        val hasCol3 = branchSpec?.children?.any { it.children.isNotEmpty() } == true
        val (gap2, width2, gap3, _) = col23Metrics(hasCol3)

        val enterZone2 = col1FarInward + gap2 / 3
        val stayZone2 = col1FarInward - metrics.zoneHysteresis
        val inZone2Or3 = if (wasInZone2 || wasInZone3) inward >= stayZone2 else inward >= enterZone2

        if (inZone2Or3 && activeBranch != null) {
            val leaves = col2RectsFor(activeBranch)
            if (leaves.isEmpty()) return EdgeHit.Branch(activeBranch)

            val col2FarInward = col1FarInward + gap2 + width2
            val enterZone3 = col2FarInward + gap3 / 3
            val stayZone3 = col2FarInward - metrics.zoneHysteresis
            val activeLeafHasChildren = branchSpec?.children?.getOrNull(activeLeafIndex)?.children?.isNotEmpty() == true
            val inZone3 = activeLeafHasChildren &&
                if (wasInZone3) inward >= stayZone3 else inward >= enterZone3

            if (inZone3) {
                val grandchildren = col3RectsFor(activeBranch, activeLeafIndex)
                if (grandchildren.isNotEmpty()) {
                    val topBound = grandchildren.first().top - metrics.verticalOvershoot
                    val bottomBound = grandchildren.last().bottom + metrics.verticalOvershoot
                    if (y !in topBound..bottomBound) return EdgeHit.Outside(activeBranch, activeLeafIndex)
                    val childIdx = findNearestVerticalBand(grandchildren, y)
                    return EdgeHit.Grandchild(activeBranch, activeLeafIndex, childIdx)
                }
            }

            val topBound = leaves.first().top - metrics.verticalOvershoot
            val bottomBound = leaves.last().bottom + metrics.verticalOvershoot
            if (y !in topBound..bottomBound) return EdgeHit.Outside(activeBranch)
            val leafIdx = findNearestVerticalBand(leaves, y)
            return EdgeHit.Leaf(activeBranch, leafIdx)
        }

        val topBound = col1Rects.first().top - metrics.verticalOvershoot * 2
        val bottomBound = col1Rects.last().bottom + metrics.verticalOvershoot * 2
        if (y !in topBound..bottomBound) return EdgeHit.Outside(activeBranch)
        val idx = findNearestVerticalBand(col1Rects, y)
        return EdgeHit.Branch(branches[idx].id)
    }

    private fun findNearestVerticalBand(rects: List<EdgeRect>, y: Int): Int {
        for (i in 0 until rects.lastIndex) {
            val mid = (rects[i].bottom + rects[i + 1].top) / 2
            if (y <= mid) return i
        }
        return rects.lastIndex
    }
}
