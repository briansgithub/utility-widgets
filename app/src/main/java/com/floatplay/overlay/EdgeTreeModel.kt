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
    AI_MODEL,
    UI_UX,
    HOVER_SPEAK,
    SYSTEM,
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

/** Level-2 leaf node specification inside a branch. */
data class EdgeLeafSpec(
    val id: String,
    val label: String,
    val iconRes: Int,
    val active: Boolean,
    val accentColor: Int = 0,
    val isRadio: Boolean = false,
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
) {
    companion object {
        const val DEAD_ZONE_WIDTH_DP = 24
        const val COL1_WIDTH_DP = 68
        /** Previous 24 dp edge buffer plus exactly one Level-1 child node width (68 dp). */
        const val COL1_GAP_DP = DEAD_ZONE_WIDTH_DP + COL1_WIDTH_DP
        const val COL2_HEIGHT_DP = 56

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
        )
    }
}

/** Result of corridor-locked hit-testing during an edge swipe. */
sealed class EdgeHit {
    data object Cancel : EdgeHit()
    data class Branch(val id: EdgeBranchId) : EdgeHit()
    data class Leaf(val branchId: EdgeBranchId, val leafIndex: Int) : EdgeHit()
    data class Outside(val activeBranch: EdgeBranchId?) : EdgeHit()
}

/**
 * Pure geometry and corridor hit-testing solver for the 2-level horizontal edge tree.
 *
 * Level 1 is always statically ordered top-to-bottom: [EdgeBranchId.JOURNAL],
 * [EdgeBranchId.UI_UX], [EdgeBranchId.HOVER_SPEAK], [EdgeBranchId.SYSTEM].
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
        val totalHeight = children.size * metrics.col2Height +
            (children.size - 1).coerceAtLeast(0) * metrics.col2Spacing
        val minTop = safe.top + metrics.pad
        val maxTop = (safe.bottom - metrics.pad - totalHeight).coerceAtLeast(minTop)
        val startTop = (parentRect.centerY - totalHeight / 2).coerceIn(minTop, maxTop)

        val col2Left = when (side) {
            EdgeSide.LEFT -> parentRect.right + effectiveCol2Gap
            EdgeSide.RIGHT -> parentRect.left - effectiveCol2Gap - effectiveCol2Width
        }
        return List(children.size) { i ->
            val top = startTop + i * (metrics.col2Height + metrics.col2Spacing)
            EdgeRect(col2Left, top, col2Left + effectiveCol2Width, top + metrics.col2Height)
        }
    }

    /**
     * Corridor-locked hit-test:
     * - Zone 0 (near edge): [EdgeHit.Cancel]
     * - Zone 1 (Column 1 band): selects Top / Middle / Bottom Level-1 branch with generous Y bands
     * - Zone 2 (Column 2 band): locks [activeBranch] and selects the leaf under [y]
     */
    fun hitTest(x: Int, y: Int, activeBranch: EdgeBranchId?, wasInZone2: Boolean): EdgeHit {
        if (branches.isEmpty() || col1Rects.isEmpty()) return EdgeHit.Cancel
        val inward = when (side) {
            EdgeSide.LEFT -> x - safe.left
            EdgeSide.RIGHT -> safe.right - x
        }
        if (inward < metrics.deadZoneWidth) return EdgeHit.Cancel

        val enterZone2 = col1FarInward + effectiveCol2Gap / 3
        val stayZone2 = col1FarInward - metrics.zoneHysteresis
        val inZone2 = if (wasInZone2) inward >= stayZone2 else inward >= enterZone2

        if (inZone2 && activeBranch != null) {
            val leaves = col2RectsFor(activeBranch)
            if (leaves.isEmpty()) return EdgeHit.Branch(activeBranch)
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
