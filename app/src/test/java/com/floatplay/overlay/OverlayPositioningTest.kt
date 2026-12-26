package com.floatplay.overlay

import org.junit.Assert.*
import org.junit.Test

class OverlayPositioningTest {
    // Pixel 9 Pro style dimensions (1280 x 2856) with status/nav/cutout insets.
    private val portraitBounds = ScreenRect(0, 0, 1280, 2856)
    private val portraitSafe = ScreenRect(0, 132, 1280, 2784)

    // Landscape-left (cutout on left, gesture bar on bottom).
    private val landscapeLeftBounds = ScreenRect(0, 0, 2856, 1280)
    private val landscapeLeftSafe = ScreenRect(132, 72, 2856, 1208)

    // Landscape-right (180-degree flip: cutout moves to right).
    private val landscapeRightBounds = ScreenRect(0, 0, 2856, 1280)
    private val landscapeRightSafe = ScreenRect(0, 72, 2724, 1208)

    private class FakePositionPrefs : PositionPrefs {
        val values = linkedMapOf<String, Float>()
        override fun contains(key: String): Boolean = key in values
        override fun getFloat(key: String, defaultValue: Float): Float = values[key] ?: defaultValue
        override fun putFloats(vararg entries: Pair<String, Float>) {
            for ((k, v) in entries) values[k] = v
        }
        override fun remove(vararg keys: String) {
            for (k in keys) values.remove(k)
        }
    }

    @Test fun orientationDerivedFromBoundsGeometry() {
        assertEquals(ScreenOrientation.PORTRAIT, ScreenOrientation.fromSize(1280, 2856))
        assertEquals(ScreenOrientation.LANDSCAPE, ScreenOrientation.fromSize(2856, 1280))
        assertEquals(ScreenOrientation.PORTRAIT, ScreenOrientation.fromSize(1080, 1080))
        assertEquals(ScreenOrientation.LANDSCAPE, ScreenOrientation.PORTRAIT.other)
        assertEquals(ScreenOrientation.PORTRAIT, ScreenOrientation.LANDSCAPE.other)
    }

    @Test fun normalizedToPixelsPinsCornersEdgesAndCenterInsideSafeArea() {
        val size = 168
        assertEquals(0 to 132, OverlayPositionMath.toPixels(NormalizedPosition(0f, 0f), portraitSafe, size, size))
        assertEquals(1280 - size to 132, OverlayPositionMath.toPixels(NormalizedPosition(1f, 0f), portraitSafe, size, size))
        assertEquals(0 to 2784 - size, OverlayPositionMath.toPixels(NormalizedPosition(0f, 1f), portraitSafe, size, size))
        assertEquals(1280 - size to 2784 - size, OverlayPositionMath.toPixels(NormalizedPosition(1f, 1f), portraitSafe, size, size))

        val (cx, cy) = OverlayPositionMath.toPixels(NormalizedPosition(0.5f, 0.5f), portraitSafe, size, size)
        assertEquals((portraitSafe.left + portraitSafe.right - size) / 2, cx)
        assertEquals((portraitSafe.top + portraitSafe.bottom - size) / 2, cy)
    }

    @Test fun degenerateZeroSpanSafeAreaDoesNotDivideByZero() {
        val tinySafe = ScreenRect(100, 200, 180, 260)
        val norm = OverlayPositionMath.fromPixels(100, 200, tinySafe, 200, 200)
        assertEquals(0.5f, norm.xFraction, 0.0001f)
        assertEquals(0.5f, norm.yFraction, 0.0001f)
        assertEquals(100 to 200, OverlayPositionMath.toPixels(norm, tinySafe, 200, 200))
    }

    @Test fun portraitToLandscapeToPortraitRoundTripHasZeroDrift() {
        val prefs = FakePositionPrefs()
        val store = OverlayPositionStore(prefs)
        val size = 168

        // User drags Play button to lower-right quadrant in portrait (e.g. x=920, y=2240).
        val startX = 920
        val startY = 2240
        val savedPortrait = OverlayPositionMath.fromPixels(startX, startY, portraitSafe, size, size)
        store.save(OverlayService.WIDGET_PLAY, ScreenOrientation.PORTRAIT, savedPortrait)

        // Rotate to landscape: resolves proportionally, stays well inside landscape safe area.
        val resolvedLand = store.resolve(OverlayService.WIDGET_PLAY, ScreenOrientation.LANDSCAPE, OverlayDefaults.PLAY)
        val (landX, landY) = OverlayPositionMath.toPixels(resolvedLand, landscapeLeftSafe, size, size)
        assertTrue("Landscape X should stay in right quadrant", landX > landscapeLeftSafe.centerX)
        assertTrue("Landscape Y should stay in lower quadrant", landY > landscapeLeftSafe.centerY)
        assertTrue("Landscape position must stay inside safe bounds",
            landX in landscapeLeftSafe.left..(landscapeLeftSafe.right - size) &&
                landY in landscapeLeftSafe.top..(landscapeLeftSafe.bottom - size))
        // Crucially, rotating did NOT create a landscape override.
        assertFalse(store.hasSaved(OverlayService.WIDGET_PLAY, ScreenOrientation.LANDSCAPE))

        // Rotate back to portrait: returns to the exact original pixel with zero drift.
        val resolvedBack = store.resolve(OverlayService.WIDGET_PLAY, ScreenOrientation.PORTRAIT, OverlayDefaults.PLAY)
        val (backX, backY) = OverlayPositionMath.toPixels(resolvedBack, portraitSafe, size, size)
        assertEquals(startX, backX)
        assertEquals(startY, backY)
    }

    @Test fun uncustomizedLandscapeTracksSubsequentPortraitDrags() {
        val store = OverlayPositionStore(FakePositionPrefs())

        // Drag to bottom-right in portrait -> landscape mirrors bottom-right.
        store.save(OverlayService.WIDGET_ROTATE, ScreenOrientation.PORTRAIT, NormalizedPosition(1.0f, 0.9f))
        val land1 = store.resolve(OverlayService.WIDGET_ROTATE, ScreenOrientation.LANDSCAPE, OverlayDefaults.ROTATE)
        assertEquals(1.0f, land1.xFraction, 0.0001f)
        assertEquals(0.9f, land1.yFraction, 0.0001f)

        // Drag to top-left in portrait -> landscape automatically mirrors top-left too.
        store.save(OverlayService.WIDGET_ROTATE, ScreenOrientation.PORTRAIT, NormalizedPosition(0.0f, 0.1f))
        val land2 = store.resolve(OverlayService.WIDGET_ROTATE, ScreenOrientation.LANDSCAPE, OverlayDefaults.ROTATE)
        assertEquals(0.0f, land2.xFraction, 0.0001f)
        assertEquals(0.1f, land2.yFraction, 0.0001f)
    }

    @Test fun independentLandscapeDragDoesNotDisturbPortrait() {
        val store = OverlayPositionStore(FakePositionPrefs())

        // User sets portrait position to bottom-right.
        store.save(OverlayService.WIDGET_BRIGHTNESS, ScreenOrientation.PORTRAIT, NormalizedPosition(1.0f, 0.85f))

        // User rotates to landscape and drags to upper-left (e.g., away from video scrub bar).
        store.save(OverlayService.WIDGET_BRIGHTNESS, ScreenOrientation.LANDSCAPE, NormalizedPosition(0.05f, 0.15f))

        // Rotating back to portrait restores the original portrait position untouched.
        val portrait = store.resolve(OverlayService.WIDGET_BRIGHTNESS, ScreenOrientation.PORTRAIT, OverlayDefaults.BRIGHTNESS)
        assertEquals(1.0f, portrait.xFraction, 0.0001f)
        assertEquals(0.85f, portrait.yFraction, 0.0001f)

        // Rotating back to landscape restores the custom landscape position.
        val landscape = store.resolve(OverlayService.WIDGET_BRIGHTNESS, ScreenOrientation.LANDSCAPE, OverlayDefaults.BRIGHTNESS)
        assertEquals(0.05f, landscape.xFraction, 0.0001f)
        assertEquals(0.15f, landscape.yFraction, 0.0001f)
    }

    @Test fun flip180DegreesShiftsEdgeDockedWidgetOutOfFlippedCutout() {
        val store = OverlayPositionStore(FakePositionPrefs())
        val size = 144

        // Docked flush to left edge in landscape-left (where cutout occupies x = 0..132).
        store.save(OverlayService.WIDGET_SNIPPETS, ScreenOrientation.LANDSCAPE, NormalizedPosition(0.0f, 0.5f))
        val pos = store.resolve(OverlayService.WIDGET_SNIPPETS, ScreenOrientation.LANDSCAPE, OverlayDefaults.SNIPPETS)

        val (xLeft, _) = OverlayPositionMath.toPixels(pos, landscapeLeftSafe, size, size)
        assertEquals(132, xLeft) // Clears left camera cutout.

        // Flip 180 degrees to landscape-right (cutout moves to right, safe.left becomes 0).
        val (xRight, _) = OverlayPositionMath.toPixels(pos, landscapeRightSafe, size, size)
        assertEquals(0, xRight) // Flush to left safe edge cleanly.

        // Right-docked widget similarly clears the right cutout on 180-degree flip.
        val rightPos = NormalizedPosition(1.0f, 0.5f)
        val (rx1, _) = OverlayPositionMath.toPixels(rightPos, landscapeLeftSafe, size, size)
        val (rx2, _) = OverlayPositionMath.toPixels(rightPos, landscapeRightSafe, size, size)
        assertEquals(2856 - size, rx1)
        assertEquals(2724 - size, rx2)
    }

    @Test fun resizingOrExpandingMacroPanelPreservesEdgeAnchoring() {
        val bubbleSize = 168
        val panelWidth = 960
        val panelHeight = 420

        // Bubble docked on right edge (1.0, 0.4).
        val rightEdge = NormalizedPosition(1.0f, 0.4f)
        val (bx, _) = OverlayPositionMath.toPixels(rightEdge, portraitSafe, bubbleSize, bubbleSize)
        assertEquals(portraitSafe.right - bubbleSize, bx)

        // Expands to 320 dp panel: right edge stays flush with safe.right without clipping off-screen.
        val (px, py) = OverlayPositionMath.toPixels(rightEdge, portraitSafe, panelWidth, panelHeight)
        assertEquals(portraitSafe.right - panelWidth, px)
        assertTrue(py in portraitSafe.top..(portraitSafe.bottom - panelHeight))

        // Left-docked bubble expands with left edge flush at safe.left.
        val leftEdge = NormalizedPosition(0.0f, 0.4f)
        val (lx, _) = OverlayPositionMath.toPixels(leftEdge, portraitSafe, panelWidth, panelHeight)
        assertEquals(portraitSafe.left, lx)
    }

    @Test fun legacyMigrationInCurrentOrientationPreservesPixelPosition() {
        val store = OverlayPositionStore(FakePositionPrefs())
        val size = 168
        val legacyX = 1000
        val legacyY = 1800

        val migrated = store.resolve(
            toolId = OverlayService.WIDGET_PLAY,
            orientation = ScreenOrientation.PORTRAIT,
            default = OverlayDefaults.PLAY,
        ) {
            OverlayPositionMath.migrateLegacyPixels(legacyX, legacyY, portraitBounds, portraitSafe, size, size)
        }

        val (restoredX, restoredY) = OverlayPositionMath.toPixels(migrated, portraitSafe, size, size)
        assertEquals(legacyX, restoredX)
        assertEquals(legacyY, restoredY)
        assertTrue(store.hasSaved(OverlayService.WIDGET_PLAY, ScreenOrientation.PORTRAIT))
        assertFalse(store.hasSaved(OverlayService.WIDGET_PLAY, ScreenOrientation.LANDSCAPE))
    }

    @Test fun legacyPortraitPixelsFirstOpenedInLandscapeMigrateWithoutCrushingToBottom() {
        val store = OverlayPositionStore(FakePositionPrefs())
        val size = 168
        // Saved in portrait (~77% down, near right edge), but user happens to upgrade while in landscape.
        val legacyPortraitX = 1080
        val legacyPortraitY = 2200

        val resolvedInLandscape = store.resolve(
            toolId = OverlayService.WIDGET_TABS,
            orientation = ScreenOrientation.LANDSCAPE,
            default = OverlayDefaults.TABS,
        ) {
            OverlayPositionMath.migrateLegacyPixels(
                legacyPortraitX,
                legacyPortraitY,
                landscapeLeftBounds,
                landscapeLeftSafe,
                size,
                size,
            )
        }

        // Must be saved under PORTRAIT (the orientation it came from), NOT crushing landscape Y to 1.0!
        assertTrue(store.hasSaved(OverlayService.WIDGET_TABS, ScreenOrientation.PORTRAIT))
        assertFalse(store.hasSaved(OverlayService.WIDGET_TABS, ScreenOrientation.LANDSCAPE))
        assertTrue("yFraction should be ~0.82, not crushed to 1.0", resolvedInLandscape.yFraction in 0.70f..0.90f)
        assertTrue("xFraction should stay near right edge", resolvedInLandscape.xFraction > 0.85f)
    }

    @Test fun clearResetsBothPortraitAndLandscape() {
        val store = OverlayPositionStore(FakePositionPrefs())
        store.save(OverlayService.WIDGET_EDGE_TREE, ScreenOrientation.PORTRAIT, NormalizedPosition(1.0f, 0.35f))
        store.save(OverlayService.WIDGET_EDGE_TREE, ScreenOrientation.LANDSCAPE, NormalizedPosition(0.0f, 0.80f))

        store.clear(OverlayService.WIDGET_EDGE_TREE)

        assertFalse(store.hasSaved(OverlayService.WIDGET_EDGE_TREE, ScreenOrientation.PORTRAIT))
        assertFalse(store.hasSaved(OverlayService.WIDGET_EDGE_TREE, ScreenOrientation.LANDSCAPE))
        assertEquals(
            OverlayDefaults.EDGE_TREE,
            store.resolve(OverlayService.WIDGET_EDGE_TREE, ScreenOrientation.PORTRAIT, OverlayDefaults.EDGE_TREE),
        )
        assertEquals(
            OverlayDefaults.EDGE_TREE,
            store.resolve(OverlayService.WIDGET_EDGE_TREE, ScreenOrientation.LANDSCAPE, OverlayDefaults.EDGE_TREE),
        )
    }
}
