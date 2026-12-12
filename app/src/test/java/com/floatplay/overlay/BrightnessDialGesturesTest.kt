package com.floatplay.overlay

import org.junit.Assert.*
import org.junit.Test

class BrightnessDialGesturesTest {
    private class Harness(
        touchSlop: Float = 20f,
        doubleTapSlop: Float = 80f,
        tapTimeoutMs: Long = 300L,
        doubleTapTimeoutMs: Long = 300L,
        private val centerX: Float = 250f,
        private val centerY: Float = 250f,
    ) {
        var now = 1000L
        var timeoutAt: Long? = null
        var singleTaps = 0
        var doubleTaps = 0
        var tripleTaps = 0
        var moves = 0
        var moveFinished = 0
        var totalMoveX = 0f
        var totalMoveY = 0f
        var adjustStarts = 0
        var adjustEnds = 0
        val adjustFractions = ArrayList<Float>()

        val gestures = BrightnessDialGestures(
            touchSlop = touchSlop,
            doubleTapSlop = doubleTapSlop,
            tapTimeoutMs = tapTimeoutMs,
            doubleTapTimeoutMs = doubleTapTimeoutMs,
            onSingleTap = { singleTaps++ },
            onDoubleTap = { doubleTaps++ },
            onTripleTap = { tripleTaps++ },
            onMove = { dx, dy ->
                moves++
                totalMoveX += dx
                totalMoveY += dy
            },
            onMoveFinished = { moveFinished++ },
            onAdjustStart = { adjustStarts++ },
            onAdjustFraction = { adjustFractions.add(it) },
            onAdjustEnd = { adjustEnds++ },
            scheduleTimeout = { delay -> timeoutAt = now + delay },
            cancelTimeout = { timeoutAt = null },
        )

        fun advance(ms: Long) {
            now += ms
            val due = timeoutAt
            if (due != null && now >= due) {
                timeoutAt = null
                gestures.onTimeout()
            }
        }

        fun down(x: Float = centerX, y: Float = centerY) {
            gestures.onDown(x, y, x, y, centerX, centerY, now)
        }

        fun move(x: Float, y: Float) {
            gestures.onMove(x, y, x, y, centerX, centerY)
        }

        fun up() {
            gestures.onUp(now)
        }

        fun tap(x: Float = centerX, y: Float = centerY, holdMs: Long = 40L, pauseAfterMs: Long = 50L) {
            down(x, y)
            now += holdMs
            up()
            now += pauseAfterMs
        }

        fun settle() {
            advance(400L)
        }
    }

    @Test fun singleTapFiresSingleTapOnceAfterDoubleTapWindow() {
        val h = Harness()
        h.tap()
        assertEquals(0, h.singleTaps)
        h.settle()
        assertEquals(1, h.singleTaps)
        assertEquals(0, h.doubleTaps)
        assertEquals(0, h.tripleTaps)
        assertEquals(0, h.moves)
        assertEquals(0, h.adjustStarts)
    }

    @Test fun doubleTapWithoutDragTogglesExtraDimWithoutSingleTapOrDrag() {
        val h = Harness()
        h.tap()
        h.tap()
        assertEquals(0, h.doubleTaps)
        h.settle()
        assertEquals(1, h.doubleTaps)
        assertEquals(0, h.singleTaps)
        assertEquals(0, h.tripleTaps)
        assertEquals(0, h.moves)
        assertEquals(0, h.adjustStarts)
    }

    @Test fun tripleTapHidesImmediatelyWithoutSingleOrDoubleTap() {
        val h = Harness()
        h.tap()
        h.tap()
        h.tap()
        assertEquals(1, h.tripleTaps)
        h.settle()
        assertEquals(1, h.tripleTaps)
        assertEquals(0, h.doubleTaps)
        assertEquals(0, h.singleTaps)
        assertEquals(0, h.moves)
        assertEquals(0, h.adjustStarts)
    }

    @Test fun longPressDoesNotTriggerSingleOrDoubleTap() {
        val h = Harness()
        // Single long press.
        h.tap(holdMs = 450L)
        h.settle()
        assertEquals(0, h.singleTaps)
        assertEquals(0, h.doubleTaps)

        // Tap followed by long press (not a quick double tap).
        h.tap(holdMs = 40L, pauseAfterMs = 60L)
        h.tap(holdMs = 450L, pauseAfterMs = 50L)
        h.settle()
        assertEquals(0, h.singleTaps)
        assertEquals(0, h.doubleTaps)
        assertEquals(0, h.tripleTaps)
    }

    @Test fun doubleTapThenDragAdjustsBrightnessWithoutExtraDimOrSingleTap() {
        val h = Harness()
        h.tap(450f, 250f)
        h.down(450f, 250f)
        h.now += 20L
        h.move(250f, 50f) // 12 o'clock -> 0.5
        h.now += 20L
        h.up()
        h.settle()
        assertEquals(1, h.adjustStarts)
        assertEquals(1, h.adjustEnds)
        assertEquals(0.5f, h.adjustFractions.last(), 0.01f)
        assertEquals(0, h.singleTaps)
        assertEquals(0, h.doubleTaps)
        assertEquals(0, h.tripleTaps)
        assertEquals(0, h.moves)
    }

    @Test fun angleTrackingMapsFullArcAtAnyRadius() {
        val h = Harness(touchSlop = 10f)
        h.tap(250f, 250f)
        h.down(250f, 250f)
        // Small radius at 9 o'clock (rel -20, 0) -> 45/270 = 0.167
        h.move(230f, 250f)
        assertEquals(1f / 6f, h.adjustFractions.last(), 0.01f)
        // Far outside dial at 12 o'clock (rel 0, -600) -> 0.5
        h.move(250f, -350f)
        assertEquals(0.5f, h.adjustFractions.last(), 0.01f)
        // Far outside dial at 3 o'clock (rel +600, 0) -> 5/6 = 0.833
        h.move(850f, 250f)
        assertEquals(5f / 6f, h.adjustFractions.last(), 0.01f)
        // Bottom-right endpoint (rel +200, +200) -> 1.0
        h.move(450f, 450f)
        assertEquals(1f, h.adjustFractions.last(), 0.01f)
        h.up()
    }

    @Test fun rotatingClockwisePastBottomDeadZoneClampsAtMax() {
        val h = Harness(touchSlop = 10f)
        h.tap(450f, 430f)
        h.down(450f, 430f)
        h.move(450f, 450f) // 4:30 -> 1.0
        assertEquals(1f, h.adjustFractions.last(), 0.01f)
        // Continue clockwise past 6 o'clock into bottom-left dead zone and min end.
        h.move(200f, 450f)
        h.move(50f, 450f)
        assertEquals(1f, h.adjustFractions.last(), 0.001f)
        // Reverse counterclockwise back into high end -> resumes tracking.
        h.move(450f, 250f) // 3 o'clock -> 5/6
        assertEquals(5f / 6f, h.adjustFractions.last(), 0.01f)
        h.up()
    }

    @Test fun rotatingCounterclockwisePastBottomDeadZoneClampsAtMin() {
        val h = Harness(touchSlop = 10f)
        h.tap(50f, 430f)
        h.down(50f, 430f)
        h.move(50f, 450f) // 7:30 -> 0.0
        assertEquals(0f, h.adjustFractions.last(), 0.01f)
        // Continue counterclockwise past 6 o'clock into bottom-right dead zone and max end.
        h.move(300f, 450f)
        h.move(450f, 450f)
        assertEquals(0f, h.adjustFractions.last(), 0.001f)
        // Reverse clockwise back into low end -> resumes tracking.
        h.move(50f, 250f) // 9 o'clock -> 1/6
        assertEquals(1f / 6f, h.adjustFractions.last(), 0.01f)
        h.up()
    }

    @Test fun singleTouchDragMovesWithoutTappingOrAdjusting() {
        val h = Harness()
        h.down(250f, 250f)
        h.move(320f, 280f)
        h.up()
        h.settle()
        assertEquals(1, h.moves)
        assertEquals(1, h.moveFinished)
        assertEquals(70f, h.totalMoveX, 0.01f)
        assertEquals(30f, h.totalMoveY, 0.01f)
        assertEquals(0, h.singleTaps)
        assertEquals(0, h.doubleTaps)
        assertEquals(0, h.adjustStarts)
    }

    @Test fun draggingAfterTwoTapsMovesInsteadOfHidingOrTogglingExtraDim() {
        val h = Harness()
        h.tap()
        h.tap()
        h.down(250f, 250f)
        h.move(350f, 250f)
        h.up()
        h.settle()
        assertEquals(1, h.moves)
        assertEquals(1, h.moveFinished)
        assertEquals(0, h.singleTaps)
        assertEquals(0, h.doubleTaps)
        assertEquals(0, h.tripleTaps)
        assertEquals(0, h.adjustStarts)
    }

    @Test fun twoTapsFarApartDoNotTriggerDoubleTap() {
        val h = Harness(doubleTapSlop = 80f)
        h.tap(x = 100f, y = 250f)
        h.tap(x = 300f, y = 250f)
        h.settle()
        assertEquals(0, h.doubleTaps)
        assertEquals(1, h.singleTaps)
    }

    @Test fun lateThirdTapCompletesDoubleTapAndStartsNewSingleTap() {
        val h = Harness(doubleTapTimeoutMs = 300L)
        h.tap()
        h.tap()
        // Advance past timeout without triggering timeout callback manually (tests synthetic clock).
        h.now += 301L
        h.tap()
        h.settle()
        assertEquals(1, h.doubleTaps)
        assertEquals(1, h.singleTaps)
        assertEquals(0, h.tripleTaps)
    }

    @Test fun multiTouchCancelsTapAndDoubleTap() {
        val h = Harness()
        h.tap()
        h.down(250f, 250f)
        h.gestures.onPointerDown()
        h.now += 40L
        h.up()
        h.settle()
        assertEquals(0, h.singleTaps)
        assertEquals(0, h.doubleTaps)
        assertEquals(0, h.tripleTaps)
    }

    @Test fun cancelEndsActiveAdjustmentAndClearsPendingTap() {
        val h = Harness()
        h.tap(450f, 250f)
        h.down(450f, 250f)
        h.move(250f, 450f)
        assertTrue(h.gestures.isAdjusting)
        h.gestures.onCancel()
        assertFalse(h.gestures.isAdjusting)
        assertEquals(1, h.adjustEnds)
        h.settle()
        assertEquals(0, h.singleTaps)
        assertEquals(0, h.doubleTaps)
    }
}
