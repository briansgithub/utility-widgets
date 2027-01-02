package com.floatplay.overlay

import org.junit.Assert.*
import org.junit.Test

class EdgeTreeModelTest {
    private val safe = EdgeRect(0, 120, 1280, 2760)
    private val metrics = EdgeTreeMetrics(
        pad = 36,
        deadZoneWidth = 84,
        col1Gap = 132,
        col1Width = 384,
        col1Height = 144,
        col1Spacing = 36,
        col2Gap = 72,
        col2Width = 480,
        col2Height = 132,
        col2Spacing = 24,
        zoneHysteresis = 30,
        verticalOvershoot = 90,
    )

    private fun sampleBranches(): List<EdgeBranchSpec> = listOf(
        EdgeBranchSpec(
            id = EdgeBranchId.JOURNAL,
            label = "Journal",
            iconRes = 0,
            activeCount = 0,
            directAction = {},
            children = emptyList(),
        ),
        EdgeBranchSpec(
            id = EdgeBranchId.UI_UX,
            label = "UI/UX tools",
            iconRes = 0,
            activeCount = 1,
            children = listOf("Browser tabs", "Photos crop", "Macros", "Snippets").map {
                EdgeLeafSpec(it, it, 0, active = false) {}
            },
        ),
        EdgeBranchSpec(
            id = EdgeBranchId.AI_MODEL,
            label = "AI Model",
            iconRes = 0,
            activeCount = 0,
            directActive = false,
            directAction = {},
            children = emptyList(),
        ),
        EdgeBranchSpec(
            id = EdgeBranchId.SYSTEM,
            label = "System tools",
            iconRes = 0,
            activeCount = 0,
            children = listOf("Play / pause", "Auto-rotate", "Brightness").map {
                EdgeLeafSpec(it, it, 0, active = false) {}
            },
        ),
        EdgeBranchSpec(
            id = EdgeBranchId.HOVER_SPEAK,
            label = "Hover speak",
            iconRes = 0,
            activeCount = 0,
            directActive = false,
            directAction = {},
            children = listOf(
                "Select to Speak", "This item", "Same sender", "To end", "Popup / On-screen", "Auto-off",
            ).map { EdgeLeafSpec(it, it, 0, active = false) {} },
        ),
    )

    @Test fun lowerLeftDefaultStaysInsideSafeBoundsWithZeroOverlap() {
        val rootY = safe.top + (safe.height * 0.74f).toInt()
        val layout = EdgeTreeLayout(0, rootY, EdgeSide.LEFT, safe, sampleBranches(), metrics)

        assertEquals(5, layout.col1Rects.size)
        // Verify static vertical order: Top = JOURNAL, UI_UX, AI_MODEL, SYSTEM, Bottom = HOVER_SPEAK.
        assertEquals(
            listOf(
                EdgeBranchId.JOURNAL,
                EdgeBranchId.UI_UX,
                EdgeBranchId.AI_MODEL,
                EdgeBranchId.SYSTEM,
                EdgeBranchId.HOVER_SPEAK,
            ),
            layout.branches.map { it.id },
        )
        assertTrue(layout.col1Rects[0].bottom < layout.col1Rects[1].top)
        assertTrue(layout.col1Rects[1].bottom < layout.col1Rects[2].top)
        assertTrue(layout.col1Rects[2].bottom < layout.col1Rects[3].top)
        assertTrue(layout.col1Rects[3].bottom < layout.col1Rects[4].top)

        for (branch in EdgeBranchId.entries) {
            val parent = layout.branchRect(branch)!!
            assertTrue(parent.left >= safe.left && parent.right <= safe.right)
            assertTrue(parent.top >= safe.top && parent.bottom <= safe.bottom)

            val leaves = layout.col2RectsFor(branch)
            if (branch == EdgeBranchId.JOURNAL || branch == EdgeBranchId.AI_MODEL) {
                assertTrue(leaves.isEmpty())
                continue
            }
            assertTrue(leaves.isNotEmpty())
            for (leaf in leaves) {
                assertTrue("Leaf must sit right of Column 1 on left edge", leaf.left > parent.right)
                assertTrue("Leaf must stay inside right bound", leaf.right <= safe.right)
                assertTrue("Leaf must stay inside vertical safe bounds", leaf.top >= safe.top && leaf.bottom <= safe.bottom)
                assertFalse(leaf.intersects(parent))
            }
        }
    }

    @Test fun rightEdgeMirrorsTreeLeftwardCleanly() {
        val rootY = safe.top + (safe.height * 0.74f).toInt()
        val layout = EdgeTreeLayout(safe.right, rootY, EdgeSide.RIGHT, safe, sampleBranches(), metrics)

        val uiBranch = layout.branchRect(EdgeBranchId.UI_UX)!!
        val uiLeaves = layout.col2RectsFor(EdgeBranchId.UI_UX)
        assertTrue(uiBranch.right < safe.right)
        for (leaf in uiLeaves) {
            assertTrue("Leaf must sit left of Column 1 on right edge", leaf.right < uiBranch.left)
            assertTrue("Leaf must stay inside left safe bound", leaf.left >= safe.left)
        }

        // Swiping inward (leftward) from right edge selects Zone 1 then Zone 2.
        assertEquals(EdgeHit.Cancel, layout.hitTest(safe.right - 20, uiBranch.centerY, null, false))
        assertEquals(EdgeHit.Branch(EdgeBranchId.UI_UX), layout.hitTest(uiBranch.centerX, uiBranch.centerY, null, false))
        assertEquals(
            EdgeHit.Leaf(EdgeBranchId.UI_UX, 3),
            layout.hitTest(uiLeaves[3].centerX, uiLeaves[3].centerY, EdgeBranchId.UI_UX, true),
        )
    }

    @Test fun corridorLockPreservesTopBranchWhenSlidingDiagonallyToBottomChild() {
        val rootY = safe.top + safe.height / 2
        val layout = EdgeTreeLayout(0, rootY, EdgeSide.LEFT, safe, sampleBranches(), metrics)

        val topBranch = layout.branchRect(EdgeBranchId.UI_UX)!!
        val snippetsLeaf = layout.col2RectsFor(EdgeBranchId.UI_UX)[3]
        val middleBranch = layout.branchRect(EdgeBranchId.HOVER_SPEAK)!!

        // Step 1: Finger enters Zone 1 over UI/UX (top branch).
        assertEquals(
            EdgeHit.Branch(EdgeBranchId.UI_UX),
            layout.hitTest(topBranch.centerX, topBranch.centerY, null, false),
        )

        // Step 2: Finger crosses into Zone 2 at Snippets' Y (even though that Y overlaps Middle branch vertically).
        val hit = layout.hitTest(snippetsLeaf.centerX, snippetsLeaf.centerY, EdgeBranchId.UI_UX, false)
        assertEquals(EdgeHit.Leaf(EdgeBranchId.UI_UX, 3), hit)

        // Step 3: Slight horizontal wobble back near Zone 1/2 boundary stays locked thanks to hysteresis.
        val wobbleX = topBranch.right - metrics.zoneHysteresis / 2
        assertEquals(
            EdgeHit.Leaf(EdgeBranchId.UI_UX, 3),
            layout.hitTest(wobbleX, snippetsLeaf.centerY, EdgeBranchId.UI_UX, true),
        )

        // Step 4: Pulling cleanly back into Zone 1 unlocks branch switching to Middle.
        assertEquals(
            EdgeHit.Branch(EdgeBranchId.HOVER_SPEAK),
            layout.hitTest(middleBranch.centerX, middleBranch.centerY, EdgeBranchId.UI_UX, true),
        )
    }

    @Test fun narrowScreenScalesColumnsToFitWithoutOverlap() {
        val narrow = EdgeRect(0, 80, 720, 1520)
        val layout = EdgeTreeLayout(0, 1100, EdgeSide.LEFT, narrow, sampleBranches(), metrics)
        val mid = layout.branchRect(EdgeBranchId.HOVER_SPEAK)!!
        val leaves = layout.col2RectsFor(EdgeBranchId.HOVER_SPEAK)
        assertTrue(leaves.first().left > mid.right)
        assertTrue(leaves.first().right <= narrow.right)
    }

    @Test fun defaultMetricsShiftColumn1InwardByOneNodeWidthOnPixel9Pro() {
        val density = 3f // Pixel 9 Pro: 1280x2856 @ 480 dpi
        val dp: (Int) -> Int = { (it * density).toInt() }
        val prodMetrics = EdgeTreeMetrics.defaults(dp)
        val rootY = safe.top + (safe.height * 0.74f).toInt()

        val leftLayout = EdgeTreeLayout(0, rootY, EdgeSide.LEFT, safe, sampleBranches(), prodMetrics)
        val leftCol1 = leftLayout.branchRect(EdgeBranchId.UI_UX)!!
        assertEquals(dp(EdgeTreeMetrics.COL1_WIDTH_DP), leftCol1.width)
        assertEquals(dp(EdgeTreeMetrics.DEAD_ZONE_WIDTH_DP) + leftCol1.width, leftCol1.left - safe.left)
        val leftLeaves = leftLayout.col2RectsFor(EdgeBranchId.UI_UX)
        assertEquals(dp(EdgeTreeMetrics.COL2_HEIGHT_DP), leftLeaves.first().height)
        assertTrue(leftLeaves.first().left > leftCol1.right)
        assertTrue(leftLeaves.first().right <= safe.right)
        assertTrue(leftLeaves.first().top >= safe.top && leftLeaves.last().bottom <= safe.bottom)

        val rightLayout = EdgeTreeLayout(safe.right, rootY, EdgeSide.RIGHT, safe, sampleBranches(), prodMetrics)
        val rightCol1 = rightLayout.branchRect(EdgeBranchId.UI_UX)!!
        assertEquals(dp(EdgeTreeMetrics.COL1_WIDTH_DP), rightCol1.width)
        assertEquals(dp(EdgeTreeMetrics.DEAD_ZONE_WIDTH_DP) + rightCol1.width, safe.right - rightCol1.right)
        val rightLeaves = rightLayout.col2RectsFor(EdgeBranchId.UI_UX)
        assertTrue(rightLeaves.first().right < rightCol1.left)
        assertTrue(rightLeaves.first().left >= safe.left)
    }

    @Test fun journalTopNodeSitsAboveUiUxAndStaysDirectActionPastCol1() {
        val rootY = safe.top + safe.height / 2
        val layout = EdgeTreeLayout(0, rootY, EdgeSide.LEFT, safe, sampleBranches(), metrics)

        val journal = layout.branchRect(EdgeBranchId.JOURNAL)!!
        val uiUx = layout.branchRect(EdgeBranchId.UI_UX)!!
        assertTrue("Journal node must sit above UI/UX", journal.bottom < uiUx.top)
        assertTrue(layout.col2RectsFor(EdgeBranchId.JOURNAL).isEmpty())

        assertEquals(
            EdgeHit.Branch(EdgeBranchId.JOURNAL),
            layout.hitTest(journal.centerX, journal.centerY, null, false),
        )
        // Sliding further inward into Zone 2 while Journal is active still resolves to Branch(JOURNAL).
        assertEquals(
            EdgeHit.Branch(EdgeBranchId.JOURNAL),
            layout.hitTest(journal.right + metrics.col2Gap + 40, journal.centerY, EdgeBranchId.JOURNAL, false),
        )
    }

    @Test fun threeLevelGeminiBranchFitsInsidePixel9ProAndLocksCorridors() {
        val density = 3f // Pixel 9 Pro: 1280x2856 @ 480 dpi
        val dp: (Int) -> Int = { (it * density).toInt() }
        val prodMetrics = EdgeTreeMetrics.defaults(dp)
        val rootY = safe.top + (safe.height * 0.74f).toInt()

        val thinking = listOf("Low", "Medium", "High", "Extra High").map { lvl ->
            EdgeLeafSpec("t_$lvl", lvl, 0, active = lvl == "High", isRadio = true) {}
        }
        val models = listOf(
            EdgeLeafSpec("m_auto", "Auto", 0, active = false, isRadio = true) {},
            EdgeLeafSpec("m_helium", "Helium", 0, active = false, children = thinking) {},
            EdgeLeafSpec("m_neon", "Neon", 0, active = true, children = thinking) {},
        )
        val branches = sampleBranches().map {
            if (it.id == EdgeBranchId.AI_MODEL) it.copy(label = "Gemini", children = models) else it
        }

        // Left edge
        val leftLayout = EdgeTreeLayout(0, rootY, EdgeSide.LEFT, safe, branches, prodMetrics)
        val col1 = leftLayout.branchRect(EdgeBranchId.AI_MODEL)!!
        val col2 = leftLayout.col2RectsFor(EdgeBranchId.AI_MODEL)
        assertEquals(3, col2.size)
        assertTrue(leftLayout.col3RectsFor(EdgeBranchId.AI_MODEL, 0).isEmpty())
        val col3 = leftLayout.col3RectsFor(EdgeBranchId.AI_MODEL, 2)
        assertEquals(4, col3.size)
        for (r in col2) {
            assertTrue(r.left > col1.right)
            assertTrue(r.right <= safe.right)
        }
        for (r in col3) {
            assertTrue("Col 3 must sit right of Col 2", r.left > col2[2].right)
            assertTrue("Col 3 must stay inside right safe bound", r.right <= safe.right)
            assertTrue("Col 3 must stay inside vertical safe bounds", r.top >= safe.top && r.bottom <= safe.bottom)
        }

        // Corridor-locked hit-test from Zone 1 -> Zone 2 (Neon) -> Zone 3 (High)
        assertEquals(
            EdgeHit.Branch(EdgeBranchId.AI_MODEL),
            leftLayout.hitTest(col1.centerX, col1.centerY, null, -1, false, false),
        )
        assertEquals(
            EdgeHit.Leaf(EdgeBranchId.AI_MODEL, 2),
            leftLayout.hitTest(col2[2].centerX, col2[2].centerY, EdgeBranchId.AI_MODEL, -1, false, false),
        )
        assertEquals(
            EdgeHit.Grandchild(EdgeBranchId.AI_MODEL, 2, 2),
            leftLayout.hitTest(col3[2].centerX, col3[2].centerY, EdgeBranchId.AI_MODEL, 2, true, false),
        )

        // Right edge mirrors cleanly leftward
        val rightLayout = EdgeTreeLayout(safe.right, rootY, EdgeSide.RIGHT, safe, branches, prodMetrics)
        val rCol2 = rightLayout.col2RectsFor(EdgeBranchId.AI_MODEL)
        val rCol3 = rightLayout.col3RectsFor(EdgeBranchId.AI_MODEL, 2)
        for (r in rCol3) {
            assertTrue("Col 3 must sit left of Col 2 on right edge", r.right < rCol2[2].left)
            assertTrue("Col 3 must stay inside left safe bound", r.left >= safe.left)
        }
    }

    @Test fun edgeHandleConstantsAreWideAndHighOpacity() {
        assertTrue(EdgeTreeOverlay.HANDLE_TOUCH_WIDTH_DP >= 32)
        assertTrue(EdgeTreeOverlay.HANDLE_VISIBLE_WIDTH_DP >= 12)
        assertTrue(EdgeTreeOverlay.HANDLE_MOVING_WIDTH_DP > EdgeTreeOverlay.HANDLE_VISIBLE_WIDTH_DP)
        assertTrue(EdgeTreeOverlay.HANDLE_TOUCH_WIDTH_DP > EdgeTreeOverlay.HANDLE_VISIBLE_WIDTH_DP)
        assertEquals(90, ToolSettings.DEFAULT_EDGE_OPACITY)
        assertTrue(ToolSettings.MIN_EDGE_OPACITY in 1 until ToolSettings.DEFAULT_EDGE_OPACITY)
        assertEquals(100, ToolSettings.MAX_EDGE_OPACITY)
        assertEquals(ToolSettings.DEFAULT_EDGE_OPACITY / 100f, EdgeTreeOverlay.IDLE_ALPHA, 0.0001f)
    }
}
