package com.floatplay.overlay

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Surface
import android.view.WindowManager

/** Immutable snapshot of display geometry used to deduplicate rotation/inset callbacks. */
data class DisplaySnapshot(
    val bounds: ScreenRect,
    val safe: ScreenRect,
    val rotation: Int,
)

/**
 * Reliable rotation & inset observer for overlay services.
 *
 * Combines `Service.onConfigurationChanged` (for 90-degree portrait/landscape changes) with
 * `DisplayManager.DisplayListener` (which also fires on 180-degree flips such as `ROTATION_90`
 * to `ROTATION_270` where the camera cutout switches sides without changing configuration
 * orientation), plus a short debounced settle check to catch insets that update asynchronously
 * after a rotation animation.
 */
class DisplayRotationObserver(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onChanged: Runnable,
) {
    constructor(
        context: Context,
        windowManager: WindowManager,
        onChanged: () -> Unit,
    ) : this(context, windowManager, Runnable(onChanged))

    private val handler = Handler(Looper.getMainLooper())
    private val displayManager: DisplayManager? = context.getSystemService(DisplayManager::class.java)
    private var registered = false
    private var lastSnapshot: DisplaySnapshot? = null

    private val settleCheck = Runnable { checkNow() }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) notifyPotentialChange()
        }
    }

    fun register() {
        if (registered) return
        registered = true
        lastSnapshot = captureSnapshot()
        displayManager?.registerDisplayListener(displayListener, handler)
    }

    fun unregister() {
        if (!registered) return
        registered = false
        handler.removeCallbacks(settleCheck)
        displayManager?.unregisterDisplayListener(displayListener)
    }

    /** Call from `Service.onConfigurationChanged`. */
    fun onConfigurationChanged() {
        if (!registered) return
        notifyPotentialChange()
    }

    private fun notifyPotentialChange() {
        checkNow()
        handler.removeCallbacks(settleCheck)
        handler.postDelayed(settleCheck, SETTLE_DELAY_MS)
    }

    private fun checkNow() {
        if (!registered) return
        val current = captureSnapshot()
        if (current != lastSnapshot) {
            lastSnapshot = current
            onChanged.run()
        }
    }

    private fun captureSnapshot(): DisplaySnapshot {
        val rotation = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        return DisplaySnapshot(
            bounds = OverlayWindowHelper.bounds(windowManager),
            safe = OverlayWindowHelper.safeArea(windowManager),
            rotation = rotation,
        )
    }

    companion object {
        private const val SETTLE_DELAY_MS = 120L
    }
}
