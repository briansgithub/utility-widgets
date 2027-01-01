package com.floatplay.overlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import java.lang.ref.WeakReference
import java.util.Locale

/** Snapshot of the active AI interface and its available models/thinking levels for the Edge Tree. */
data class AiTreeSnapshot(
    val surface: AiSurface,
    val currentState: AiCurrentState?,
    val catalog: AiCatalog,
    val defaultTarget: AiSelectionTarget,
)

/** In-process bridge between [OverlayService] (Edge Tree) and [MacroAccessibilityService]. */
object AiModelBridge {
    private var controllerRef: WeakReference<AiModelController>? = null

    internal fun attach(controller: AiModelController) {
        controllerRef = WeakReference(controller)
    }

    internal fun detach(controller: AiModelController) {
        if (controllerRef?.get() === controller) controllerRef = null
    }

    fun currentSurface(): AiSurface? = controllerRef?.get()?.detectCurrentSurface()

    fun currentTreeSnapshot(context: Context): AiTreeSnapshot? =
        controllerRef?.get()?.currentTreeSnapshot()

    fun cachedTreeSnapshot(): AiTreeSnapshot? =
        controllerRef?.get()?.cachedTreeSnapshot()

    fun selectFromEdgeTree(context: Context, surface: AiSurface, target: AiSelectionTarget) {
        val controller = controllerRef?.get()
        if (controller == null) {
            Toast.makeText(context, R.string.macro_accessibility_needed, Toast.LENGTH_LONG).show()
            return
        }
        controller.scheduleSelectFromEdgeTree(surface, target)
    }

    fun openFromEdgeTree(context: Context) {
        val controller = controllerRef?.get()
        if (controller == null) {
            Toast.makeText(context, R.string.macro_accessibility_needed, Toast.LENGTH_LONG).show()
            return
        }
        controller.scheduleOpenPickerForCurrentSurface()
    }
}

internal class AiModelController(
    private val service: AccessibilityService,
    private val handler: Handler,
) {
    private data class FlatNode(
        val info: AccessibilityNodeInfo,
        val text: String,
        val desc: String,
        val id: String,
        val bounds: Rect,
        val clickable: Boolean,
        val enabled: Boolean,
        val windowId: Int,
        val isPopupWindow: Boolean,
    ) {
        val bestLabel: String get() = desc.ifEmpty { text }
    }

    private data class WindowSnapshot(
        val surface: AiSurface,
        val focusedWindow: AccessibilityWindowInfo,
        val popupWindow: AccessibilityWindowInfo?,
        val mainNodes: List<FlatNode>,
        val popupNodes: List<FlatNode>,
    ) {
        val allNodes: List<FlatNode> get() = if (popupNodes.isEmpty()) mainNodes else popupNodes + mainNodes
    }

    private enum class Phase {
        IDLE,
        // Gemini App & Gemini Web
        GEMINI_WAIT_MODEL_MENU,
        GEMINI_WAIT_AFTER_MODEL,
        GEMINI_WAIT_THINK_MENU,
        GEMINI_WAIT_THINK_OPTIONS,
        // Antigravity App
        AGY_APP_WAIT_MODEL_SHEET,
        AGY_APP_WAIT_AFTER_MODEL,
        AGY_APP_WAIT_EFFORT_SHEET,
        // Antigravity Web & PWA
        AGY_WEB_WAIT_MODEL_SHEET,
        AGY_WEB_WAIT_EFFORT_SHEET,
        // Active catalog refresh
        REFRESH_WAIT_MENU,
        REFRESH_WAIT_SUBMENU,
    }

    private data class ActiveRun(
        val surface: AiSurface,
        val target: AiSelectionTarget,
        val silent: Boolean,
        var phase: Phase,
        var phaseEnteredAtMs: Long,
        var lastActionAtMs: Long = 0L,
        var retries: Int = 0,
        var needThinking: Boolean = true,
        val onDone: ((Boolean, String?) -> Unit)? = null,
    )

    private var pickerOverlay: AiModelPickerOverlay? = null
    private var activeRun: ActiveRun? = null
    private var sessionSurface: AiSurface? = null
    private var cachedSurface: AiSurface? = null
    private var cachedPackage: String? = null
    private var cachedState: AiCurrentState? = null
    private var autoAppliedThisSession = false
    private var autoApplyUnreadTries = 0
    private var lastMismatchLabel: String? = null
    private var lastPassiveScrapeMs = 0L
    private var lastNonAiClearMs = 0L

    private val autoApplyRunnable = Runnable { maybeRunAutoApply() }
    private val stepPollRunnable = Runnable { stepActiveRun() }

    // Passive surface tracking is coalesced: bursts of accessibility events (scrolling, content
    // updates) run one snapshot pass instead of copying the window tree for every event.
    private val passiveEventRunnable = Runnable { handlePassiveAccessibilityUpdate() }
    private var passiveEventFirstScheduledMs = 0L

    fun attach() {
        AiModelBridge.attach(this)
    }

    fun detach() {
        AiModelBridge.detach(this)
        cancelRun(null)
        clearCachedSurface()
        pickerOverlay?.dismiss()
        pickerOverlay = null
        handler.removeCallbacks(autoApplyRunnable)
        handler.removeCallbacks(stepPollRunnable)
        handler.removeCallbacks(passiveEventRunnable)
    }

    fun onAccessibilityEvent(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg == service.packageName) return
        if (pkg == "com.android.systemui" && event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        // Always advance an active selection run on any relevant window/content update.
        if (activeRun != null) {
            if (!handler.hasCallbacks(stepPollRunnable)) {
                handler.postDelayed(stepPollRunnable, 55L)
            }
            return
        }

        // Coalesce: run one passive pass shortly after the first event of a burst, and at least
        // every PASSIVE_EVENT_MAX_WAIT_MS while events keep coming.
        val nowMs = SystemClock.uptimeMillis()
        if (!handler.hasCallbacks(passiveEventRunnable)) {
            passiveEventFirstScheduledMs = nowMs
            handler.postDelayed(passiveEventRunnable, PASSIVE_EVENT_COALESCE_MS)
        } else if (nowMs - passiveEventFirstScheduledMs >= PASSIVE_EVENT_MAX_WAIT_MS) {
            handler.removeCallbacks(passiveEventRunnable)
            handler.post(passiveEventRunnable)
        }
    }

    private fun handlePassiveAccessibilityUpdate() {
        val snapshot = captureSnapshot()
        if (snapshot == null) {
            // Only clear the session if a real non-AI app owns focus (ignore transient Bard trampoline / IME).
            if (isRealNonAiForeground()) {
                clearCachedSurface()
                if (sessionSurface != null) {
                    sessionSurface = null
                    autoAppliedThisSession = false
                    lastNonAiClearMs = SystemClock.uptimeMillis()
                    handler.removeCallbacks(autoApplyRunnable)
                }
                pickerOverlay?.dismiss()
                pickerOverlay = null
            }
            return
        }

        updateCachedSurface(snapshot)

        // Passive auto-capture whenever a picker menu is visible on screen.
        val now = SystemClock.uptimeMillis()
        if (now - lastPassiveScrapeMs >= 300L) {
            lastPassiveScrapeMs = now
            passiveScrape(snapshot)
        }

        val surface = snapshot.surface
        if (surface.family != sessionSurface?.family) {
            pickerOverlay?.dismiss()
            pickerOverlay = null
            sessionSurface = surface
            autoAppliedThisSession = false
            autoApplyUnreadTries = 0
            lastMismatchLabel = null
            handler.removeCallbacks(autoApplyRunnable)
            if (AiModelCatalogStore.autoApplyEnabled(service)) {
                handler.postDelayed(autoApplyRunnable, AUTO_APPLY_DEBOUNCE_MS)
            }
        } else {
            sessionSurface = surface
            if (!autoAppliedThisSession && AiModelCatalogStore.autoApplyEnabled(service)) {
                // E.g. Antigravity opened on conversation list and user just entered a chat where the model pill appeared.
                if (!handler.hasCallbacks(autoApplyRunnable)) {
                    handler.postDelayed(autoApplyRunnable, AUTO_APPLY_DEBOUNCE_MS)
                }
            }
        }
    }

    /**
     * Last known AI snapshot without copying any window tree. Used to open the Edge tree immediately;
     * the caller refreshes with [currentTreeSnapshot] right afterwards.
     */
    fun cachedTreeSnapshot(): AiTreeSnapshot? {
        val surf = cachedSurface ?: return null
        val topPkg = topActiveAppWindow()?.root?.packageName?.toString()?.takeIf { it.isNotEmpty() }
        if (topPkg != null && topPkg != service.packageName && topPkg != cachedPackage) return null
        if (topPkg != null && topPkg != service.packageName && !isCandidateAiPackage(topPkg)) return null
        return AiTreeSnapshot(
            surface = surf,
            currentState = cachedState,
            catalog = AiModelCatalogStore.catalog(service, surf.family),
            defaultTarget = AiModelCatalogStore.defaultTarget(service, surf.family),
        )
    }
    fun detectCurrentSurface(): AiSurface? = currentTreeSnapshot()?.surface

    fun currentTreeSnapshot(): AiTreeSnapshot? {
        val focused = topActiveAppWindow()
        val focusedRoot = focused?.root
        val topPkg = focusedRoot?.packageName?.toString()?.takeIf { it.isNotEmpty() }

        // 1. Fast negative path (<1 ms): non-AI app cannot host any of the 5 interfaces.
        if (topPkg != null && topPkg != service.packageName && !isCandidateAiPackage(topPkg)) {
            clearCachedSurface()
            return null
        }

        // 2. Browsers can host multiple tabs (gemini.google.com, antigravity.google.com, or unrelated sites)
        //    under the same package name: verify the live URL bar in O(1) (<2 ms) before trusting cache.
        if (topPkg != null && AiSurfaceDetector.isBrowserPackage(topPkg) && focusedRoot != null) {
            val urlHost = findBrowserHostFast(focusedRoot, topPkg)
            if (urlHost != null) {
                val expectedSurface = when (urlHost) {
                    AiSurfaceDetector.HOST_GEMINI -> AiSurface.GEMINI_WEB
                    AiSurfaceDetector.HOST_ANTIGRAVITY -> AiSurface.ANTIGRAVITY_WEB
                    else -> {
                        clearCachedSurface()
                        return null
                    }
                }
                if (cachedSurface == expectedSurface) {
                    return AiTreeSnapshot(
                        surface = expectedSurface,
                        currentState = cachedState,
                        catalog = AiModelCatalogStore.catalog(service, expectedSurface.family),
                        defaultTarget = AiModelCatalogStore.defaultTarget(service, expectedSurface.family),
                    )
                }
                // Tab switched to a different AI host: clear stale cache and capture fresh state below.
                clearCachedSurface()
            } else {
                // No visible URL bar (PWA or keyboard-hidden Chrome toolbar): check title before trusting cache.
                val titleLower = focused.title?.toString().orEmpty().lowercase(Locale.ROOT)
                val cachedIsAgy = cachedSurface == AiSurface.ANTIGRAVITY_WEB || cachedSurface == AiSurface.ANTIGRAVITY_PWA
                val mismatch = (cachedIsAgy && titleLower.contains("gemini") && !titleLower.contains("antigravity")) ||
                    (cachedSurface == AiSurface.GEMINI_WEB && titleLower.contains("antigravity") && !titleLower.contains("gemini"))
                if (mismatch) {
                    clearCachedSurface()
                } else {
                    val surf = cachedSurface
                    if (surf != null && topPkg == cachedPackage) {
                        return AiTreeSnapshot(
                            surface = surf,
                            currentState = cachedState,
                            catalog = AiModelCatalogStore.catalog(service, surf.family),
                            defaultTarget = AiModelCatalogStore.defaultTarget(service, surf.family),
                        )
                    }
                }
            }
        } else {
            // 3. Google App hosts both Gemini and Google Search/Discover: ensure window title matches Gemini.
            val title = focused?.title?.toString().orEmpty()
            val googleNonGemini = topPkg == AiSurfaceDetector.PKG_GOOGLE_APP &&
                title.isNotEmpty() && !title.equals("Gemini", ignoreCase = true)
            if (googleNonGemini) {
                clearCachedSurface()
            } else {
                val surf = cachedSurface
                if (surf != null && (topPkg == null || topPkg == cachedPackage || topPkg == service.packageName)) {
                    return AiTreeSnapshot(
                        surface = surf,
                        currentState = cachedState,
                        catalog = AiModelCatalogStore.catalog(service, surf.family),
                        defaultTarget = AiModelCatalogStore.defaultTarget(service, surf.family),
                    )
                }
            }
        }

        // 4. Cold cache or tab switch: capture snapshot once and cache it.
        val snapshot = captureSnapshot() ?: run {
            clearCachedSurface()
            return null
        }
        updateCachedSurface(snapshot)
        passiveScrape(snapshot)
        val surface = snapshot.surface
        return AiTreeSnapshot(
            surface = surface,
            currentState = cachedState,
            catalog = AiModelCatalogStore.catalog(service, surface.family),
            defaultTarget = AiModelCatalogStore.defaultTarget(service, surface.family),
        )
    }

    private fun updateCachedSurface(snapshot: WindowSnapshot) {
        val pkg = snapshot.focusedWindow.root?.packageName?.toString().orEmpty()
        val state = readCurrentState(snapshot)
        if (snapshot.surface != cachedSurface || state != null) {
            cachedState = state
        }
        cachedSurface = snapshot.surface
        if (pkg.isNotEmpty()) cachedPackage = pkg
    }

    private fun clearCachedSurface() {
        cachedSurface = null
        cachedPackage = null
        cachedState = null
    }

    private fun topActiveAppWindow(): AccessibilityWindowInfo? {
        val allWindows = service.windows ?: return null
        return allWindows.asSequence()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isActive || it.isFocused) }
            .maxByOrNull { it.layer }
            ?: allWindows.asSequence()
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .maxByOrNull { it.layer }
    }

    private fun findBrowserHostFast(root: AccessibilityNodeInfo, pkg: String): String? {
        val candidateIds = listOf(
            "$pkg:id/url_bar",
            "$pkg:id/mozac_browser_toolbar_url_view",
            "$pkg:id/location_bar_edit_text",
            "$pkg:id/url_field",
            "$pkg:id/ADDRESSBAR_URL_BOX",
        )
        for (viewId in candidateIds) {
            val nodes = try {
                root.findAccessibilityNodeInfosByViewId(viewId)
            } catch (_: RuntimeException) {
                null
            }
            if (nodes.isNullOrEmpty()) continue
            for (node in nodes) {
                val text = node.text?.toString()?.trim().orEmpty()
                val host = AiModelParsing.extractBrowserHost(text)
                if (host != null) return host
            }
        }
        return null
    }

    private fun isCandidateAiPackage(pkg: String): Boolean =
        pkg == AiSurfaceDetector.PKG_GOOGLE_APP ||
            pkg == AiSurfaceDetector.PKG_ANTIGRAVITY ||
            pkg == AiSurfaceDetector.PKG_BARD_STUB ||
            pkg.startsWith("org.chromium.webapk.") ||
            AiSurfaceDetector.isBrowserPackage(pkg)

    fun scheduleSelectFromEdgeTree(surface: AiSurface, target: AiSelectionTarget) {
        AiModelCatalogStore.setDefaultTarget(service, surface.family, target)
        autoAppliedThisSession = true
        handler.postDelayed({ startSelection(surface, target, silent = false) }, 80L)
    }

    fun scheduleOpenPickerForCurrentSurface() {
        handler.postDelayed({ openPickerForCurrentSurface() }, 70L)
    }

    fun openPickerForCurrentSurface() {
        val snapshot = captureSnapshot()
        if (snapshot == null) {
            Toast.makeText(service, R.string.ai_model_unsupported_app, Toast.LENGTH_SHORT).show()
            return
        }
        passiveScrape(snapshot)
        val surface = snapshot.surface
        val currentState = readCurrentState(snapshot)
        val catalog = AiModelCatalogStore.catalog(service, surface.family)
        val defaultTarget = AiModelCatalogStore.defaultTarget(service, surface.family)
        val autoApply = AiModelCatalogStore.autoApplyEnabled(service)

        pickerOverlay?.dismiss()
        val overlay = AiModelPickerOverlay(
            context = service,
            surface = surface,
            catalog = catalog,
            currentState = currentState,
            defaultTarget = defaultTarget,
            autoApplyEnabled = autoApply,
            onApply = { target, saveAsDefault ->
                if (saveAsDefault) {
                    AiModelCatalogStore.setDefaultTarget(service, surface.family, target)
                }
                autoAppliedThisSession = true
                startSelection(surface, target, silent = false)
            },
            onToggleAutoApply = { enabled ->
                AiModelCatalogStore.setAutoApplyEnabled(service, enabled)
                Toast.makeText(
                    service,
                    if (enabled) R.string.ai_model_auto_apply_on else R.string.ai_model_auto_apply_off,
                    Toast.LENGTH_SHORT,
                ).show()
            },
            onRefresh = {
                startRefresh(surface) {
                    handler.postDelayed({ openPickerForCurrentSurface() }, 200L)
                }
            },
        )
        pickerOverlay = overlay
        overlay.show()
    }

    private fun maybeRunAutoApply() {
        if (activeRun != null || !AiModelCatalogStore.autoApplyEnabled(service)) return
        val snapshot = captureSnapshot() ?: return
        val surface = snapshot.surface
        if (surface != sessionSurface || autoAppliedThisSession) return

        // Wait until the trigger control is actually visible on screen (e.g., skip Antigravity conversation list).
        if (findTriggerNode(snapshot) == null) return

        val target = AiModelCatalogStore.defaultTarget(service, surface.family)
        val current = readCurrentState(snapshot)
        // Antigravity Web/PWA briefly renders "No Model Selected" while hydrating its remote connection; wait for it.
        if ((surface == AiSurface.ANTIGRAVITY_WEB || surface == AiSurface.ANTIGRAVITY_PWA) &&
            current?.rawLabel.equals("No Model Selected", ignoreCase = true)
        ) {
            return
        }
        val catalog = AiModelCatalogStore.catalog(service, surface.family)
        val opt = catalog.models.firstOrNull { AiModelParsing.modelMatches(it.displayName, target.model) }
        val needThinking = opt?.supportsThinking != false && !target.model.equals("Auto", ignoreCase = true) &&
            !target.model.startsWith("Orchestrator", ignoreCase = true)

        // Never change anything unless the CURRENT model/thinking was actually read and is confirmed different.
        if (current?.model == null || (needThinking && current.thinking == null)) {
            if (autoApplyUnreadTries++ < AUTO_APPLY_MAX_UNREAD_TRIES) {
                handler.removeCallbacks(autoApplyRunnable)
                handler.postDelayed(autoApplyRunnable, AUTO_APPLY_RECHECK_MS)
            } else {
                Log.d(TAG, "Auto-apply skipped: could not read current model on $surface")
                autoApplyUnreadTries = 0
                autoAppliedThisSession = true
            }
            return
        }
        if (alreadyMatches(surface, current, target, needThinking)) {
            Log.d(TAG, "Auto-apply skipped: $surface already at ${target.model}/${target.thinking}")
            autoApplyUnreadTries = 0
            autoAppliedThisSession = true
            lastMismatchLabel = null
            return
        }
        // Debounce transitional header text: require the same differing label on two consecutive reads.
        val label = current.rawLabel
        if (label != lastMismatchLabel) {
            lastMismatchLabel = label
            handler.removeCallbacks(autoApplyRunnable)
            handler.postDelayed(autoApplyRunnable, AUTO_APPLY_RECHECK_MS)
            return
        }
        lastMismatchLabel = null
        autoApplyUnreadTries = 0
        autoAppliedThisSession = true
        startSelection(surface, target, silent = true)
    }

    fun startSelection(
        surface: AiSurface,
        target: AiSelectionTarget,
        silent: Boolean,
        onDone: ((Boolean, String?) -> Unit)? = null,
    ) {
        cancelRun(null)
        val snapshot = captureSnapshot()
        if (snapshot == null || snapshot.surface.family != surface.family) {
            if (!silent) Toast.makeText(service, R.string.ai_model_unsupported_app, Toast.LENGTH_SHORT).show()
            onDone?.invoke(false, "Target interface not active")
            return
        }
        val activeSurface = snapshot.surface
        updateCachedSurface(snapshot)

        val current = readCurrentState(snapshot)
        val catalog = AiModelCatalogStore.catalog(service, activeSurface.family)
        val opt = catalog.models.firstOrNull { AiModelParsing.modelMatches(it.displayName, target.model) }
        val needThinking = opt?.supportsThinking != false && !target.model.equals("Auto", ignoreCase = true) &&
            !target.model.startsWith("Orchestrator", ignoreCase = true)

        if (alreadyMatches(activeSurface, current, target, needThinking)) {
            if (!silent) {
                Toast.makeText(
                    service,
                    service.getString(R.string.ai_model_already_set, formatTarget(target, needThinking)),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            onDone?.invoke(true, null)
            return
        }

        val trigger = findTriggerNode(snapshot)
        if (trigger == null) {
            if (!silent) Toast.makeText(service, R.string.ai_model_trigger_missing, Toast.LENGTH_SHORT).show()
            onDone?.invoke(false, "Model picker button not visible")
            return
        }

        val now = SystemClock.uptimeMillis()
        val initialPhase = when (activeSurface) {
            AiSurface.GEMINI_APP, AiSurface.GEMINI_WEB -> {
                if (AiModelParsing.modelMatches(current?.model, target.model) && needThinking) {
                    Phase.GEMINI_WAIT_THINK_MENU
                } else {
                    Phase.GEMINI_WAIT_MODEL_MENU
                }
            }
            AiSurface.ANTIGRAVITY_APP -> {
                if (AiModelParsing.modelMatches(current?.model, target.model) && needThinking) {
                    Phase.AGY_APP_WAIT_AFTER_MODEL
                } else {
                    Phase.AGY_APP_WAIT_MODEL_SHEET
                }
            }
            AiSurface.ANTIGRAVITY_WEB, AiSurface.ANTIGRAVITY_PWA -> Phase.AGY_WEB_WAIT_MODEL_SHEET
        }

        Log.d(TAG, "startSelection: surface=$activeSurface target=${target.model}/${target.thinking} current=${current?.model}/${current?.thinking} initial=$initialPhase")
        activeRun = ActiveRun(
            surface = activeSurface,
            target = target,
            silent = silent,
            phase = initialPhase,
            phaseEnteredAtMs = now,
            lastActionAtMs = now,
            needThinking = needThinking,
            onDone = onDone,
        )
        clickNode(trigger)
        handler.postDelayed(stepPollRunnable, 140L)
    }

    private fun startRefresh(surface: AiSurface, onComplete: () -> Unit) {
        cancelRun(null)
        val snapshot = captureSnapshot()
        if (snapshot == null || snapshot.surface != surface) {
            Toast.makeText(service, R.string.ai_model_unsupported_app, Toast.LENGTH_SHORT).show()
            return
        }
        val trigger = findTriggerNode(snapshot)
        if (trigger == null) {
            Toast.makeText(service, R.string.ai_model_trigger_missing, Toast.LENGTH_SHORT).show()
            return
        }
        val now = SystemClock.uptimeMillis()
        Log.d(TAG, "startRefresh: surface=$surface")
        activeRun = ActiveRun(
            surface = surface,
            target = AiModelCatalogStore.defaultTarget(service, surface.family),
            silent = true,
            phase = Phase.REFRESH_WAIT_MENU,
            phaseEnteredAtMs = now,
            lastActionAtMs = now,
            onDone = { _, _ -> onComplete() },
        )
        clickNode(trigger)
        handler.postDelayed(stepPollRunnable, 180L)
    }

    private fun stepActiveRun() {
        handler.removeCallbacks(stepPollRunnable)
        val run = activeRun ?: return
        val now = SystemClock.uptimeMillis()
        if (now - run.phaseEnteredAtMs > PHASE_TIMEOUT_MS) {
            finishRun(run, success = false, message = service.getString(R.string.ai_model_timeout))
            return
        }

        val snapshot = captureSnapshot()
        if (snapshot == null || snapshot.surface.family != run.surface.family) {
            if (now - run.phaseEnteredAtMs > 900L) {
                finishRun(run, success = false, message = null)
            } else {
                handler.postDelayed(stepPollRunnable, 100L)
            }
            return
        }

        passiveScrape(snapshot)

        when (run.phase) {
            Phase.GEMINI_WAIT_MODEL_MENU -> stepGeminiModelMenu(run, snapshot, now)
            Phase.GEMINI_WAIT_AFTER_MODEL -> stepGeminiWaitAfterModel(run, snapshot, now)
            Phase.GEMINI_WAIT_THINK_MENU -> stepGeminiThinkMenu(run, snapshot, now)
            Phase.GEMINI_WAIT_THINK_OPTIONS -> stepGeminiThinkOptions(run, snapshot, now)
            Phase.AGY_APP_WAIT_MODEL_SHEET -> stepAgyAppModelSheet(run, snapshot, now)
            Phase.AGY_APP_WAIT_AFTER_MODEL -> stepAgyAppAfterModel(run, snapshot, now)
            Phase.AGY_APP_WAIT_EFFORT_SHEET -> stepAgyAppEffortSheet(run, snapshot, now)
            Phase.AGY_WEB_WAIT_MODEL_SHEET -> stepAgyWebModelSheet(run, snapshot, now)
            Phase.AGY_WEB_WAIT_EFFORT_SHEET -> stepAgyWebEffortSheet(run, snapshot, now)
            Phase.REFRESH_WAIT_MENU -> stepRefreshMenu(run, snapshot, now)
            Phase.REFRESH_WAIT_SUBMENU -> stepRefreshSubmenu(run, snapshot, now)
            Phase.IDLE -> Unit
        }
    }

    private fun stepGeminiModelMenu(run: ActiveRun, snapshot: WindowSnapshot, now: Long) {
        val menuNodes = geminiMenuNodes(snapshot)
        val targetNode = findGeminiModelNode(menuNodes, run.target.model)
        if (targetNode != null) {
            clickNode(targetNode)
            if (!run.needThinking) {
                finishRun(run, success = true, message = formatTarget(run.target, false))
            } else {
                advance(run, Phase.GEMINI_WAIT_AFTER_MODEL, now)
                handler.postDelayed(stepPollRunnable, 180L)
            }
            return
        }

        // Geometry fallback ONLY if Gemini native Pop-Up Window exists but exposes no text nodes.
        val popup = snapshot.popupWindow
        if (run.surface == AiSurface.GEMINI_APP && popup != null && menuNodes.isEmpty() && now - run.phaseEnteredAtMs > 280L) {
            val rect = Rect().also(popup::getBoundsInScreen)
            val y = geminiFallbackModelY(rect, run.target.model)
            if (y != null) {
                tapPoint(rect.centerX(), y)
                if (!run.needThinking) {
                    finishRun(run, success = true, message = formatTarget(run.target, false))
                } else {
                    advance(run, Phase.GEMINI_WAIT_AFTER_MODEL, now)
                    handler.postDelayed(stepPollRunnable, 220L)
                }
                return
            }
        }
        handler.postDelayed(stepPollRunnable, 80L)
    }

    private fun stepGeminiWaitAfterModel(run: ActiveRun, snapshot: WindowSnapshot, now: Long) {
        val menuStillOpen = isGeminiMenuOpen(snapshot)
        if (menuStillOpen) {
            // If Gemini Web kept the menu open after selecting the model and Thinking level is visible, proceed directly.
            if (now - run.phaseEnteredAtMs > 320L) {
                val menuNodes = geminiMenuNodes(snapshot)
                val targetSelected = menuNodes.any {
                    val l = it.bestLabel.lowercase(Locale.ROOT)
                    l.startsWith("selected ") && l.contains(run.target.model.lowercase(Locale.ROOT))
                }
                val hasThinkingRow = menuNodes.any { it.bestLabel.startsWith("Thinking level", ignoreCase = true) }
                if (targetSelected && hasThinkingRow) {
                    advance(run, Phase.GEMINI_WAIT_THINK_MENU, now)
                    stepGeminiThinkMenu(run, snapshot, now)
                    return
                }
            }
            handler.postDelayed(stepPollRunnable, 70L)
            return
        }
        val current = readCurrentState(snapshot)
        if (current != null && AiModelParsing.modelMatches(current.model, run.target.model)) {
            if (AiModelParsing.thinkingMatches(current.thinking, run.target.thinking)) {
                finishRun(run, success = true, message = formatTarget(run.target, true))
                return
            }
            val trigger = findTriggerNode(snapshot)
            if (trigger != null) {
                clickNode(trigger)
                advance(run, Phase.GEMINI_WAIT_THINK_MENU, now)
                handler.postDelayed(stepPollRunnable, 140L)
                return
            }
        }
        handler.postDelayed(stepPollRunnable, 80L)
    }

    private fun stepGeminiThinkMenu(run: ActiveRun, snapshot: WindowSnapshot, now: Long) {
        val menuNodes = geminiMenuNodes(snapshot)
        // If thinking options are already expanded, click the target level immediately.
        val existingLevel = findGeminiThinkingLevelNode(menuNodes, run.target.thinking)
        if (existingLevel != null) {
            clickNode(existingLevel)
            finishRun(run, success = true, message = formatTarget(run.target, true))
            return
        }
        val thinkingRow = menuNodes.firstOrNull {
            it.bestLabel.startsWith("Thinking level", ignoreCase = true) ||
                it.text.startsWith("Thinking level", ignoreCase = true)
        }
        if (thinkingRow != null) {
            clickNode(thinkingRow)
            advance(run, Phase.GEMINI_WAIT_THINK_OPTIONS, now)
            handler.postDelayed(stepPollRunnable, 150L)
            return
        }

        val popup = snapshot.popupWindow
        if (run.surface == AiSurface.GEMINI_APP && popup != null && menuNodes.isEmpty() && now - run.phaseEnteredAtMs > 280L) {
            val rect = Rect().also(popup::getBoundsInScreen)
            if (rect.height() >= 880) {
                tapPoint(rect.centerX(), rect.bottom - 100)
                advance(run, Phase.GEMINI_WAIT_THINK_OPTIONS, now)
                handler.postDelayed(stepPollRunnable, 220L)
                return
            }
        }
        handler.postDelayed(stepPollRunnable, 80L)
    }

    private fun stepGeminiThinkOptions(run: ActiveRun, snapshot: WindowSnapshot, now: Long) {
        val menuNodes = geminiMenuNodes(snapshot)
        val targetLevel = findGeminiThinkingLevelNode(menuNodes, run.target.thinking)
        if (targetLevel != null) {
            clickNode(targetLevel)
            finishRun(run, success = true, message = formatTarget(run.target, true))
            return
        }

        val popup = snapshot.popupWindow
        if (run.surface == AiSurface.GEMINI_APP && popup != null && menuNodes.isEmpty() && now - run.phaseEnteredAtMs > 280L) {
            val rect = Rect().also(popup::getBoundsInScreen)
            if (rect.height() >= 1300) {
                val y = geminiFallbackThinkingY(rect, run.target.thinking)
                if (y != null) {
                    tapPoint(rect.centerX(), y)
                    finishRun(run, success = true, message = formatTarget(run.target, true))
                    return
                }
            }
        }
        handler.postDelayed(stepPollRunnable, 80L)
    }

    private fun stepAgyAppModelSheet(run: ActiveRun, snapshot: WindowSnapshot, now: Long) {
        val nodes = snapshot.allNodes
        val isSheetOpen = nodes.any { it.text.equals("Select model", ignoreCase = true) }
        if (!isSheetOpen) {
            handler.postDelayed(stepPollRunnable, 80L)
            return
        }
        // Let the Material bottom sheet finish sliding up so bounds/hit targets are settled.
        if (now - run.phaseEnteredAtMs < 240L) {
            handler.postDelayed(stepPollRunnable, 80L)
            return
        }
        val modelNode = nodes.firstOrNull { node ->
            node.text.isNotEmpty() &&
                !node.text.equals("Select model", ignoreCase = true) &&
                AiModelParsing.modelMatches(node.text, run.target.model)
        }
        if (modelNode == null) {
            finishRun(run, success = false, message = service.getString(R.string.ai_model_not_found, run.target.model))
            return
        }
        clickNode(modelNode)
        if (!run.needThinking) {
            handler.postDelayed({ dismissSheetIfOpen(AiSurface.ANTIGRAVITY_APP) }, 220L)
            finishRun(run, success = true, message = formatTarget(run.target, false))
            return
        }
        advance(run, Phase.AGY_APP_WAIT_AFTER_MODEL, now)
        handler.postDelayed(stepPollRunnable, 240L)
    }

    private fun stepAgyAppAfterModel(run: ActiveRun, snapshot: WindowSnapshot, now: Long) {
        val nodes = snapshot.allNodes
        val isSheetOpen = nodes.any { it.text.equals("Select model", ignoreCase = true) }
        if (!isSheetOpen) {
            // Tapping a model closed the sheet; re-open if effort still needs changing.
            val current = readCurrentState(snapshot)
            if (current != null && AiModelParsing.thinkingMatches(current.thinking, run.target.thinking)) {
                finishRun(run, success = true, message = formatTarget(run.target, true))
                return
            }
            val trigger = findTriggerNode(snapshot)
            if (trigger != null && run.retries < 1) {
                run.retries++
                clickNode(trigger)
                run.phaseEnteredAtMs = now
                handler.postDelayed(stepPollRunnable, 180L)
                return
            }
            handler.postDelayed(stepPollRunnable, 80L)
            return
        }

        // Sheet is open: check Effort row value.
        val effortIdx = nodes.indexOfFirst { it.text.equals("Effort", ignoreCase = true) }
        if (effortIdx >= 0) {
            val currentEffort = nodes.getOrNull(effortIdx + 1)?.text
            if (AiModelParsing.thinkingMatches(currentEffort, run.target.thinking)) {
                dismissSheetIfOpen(AiSurface.ANTIGRAVITY_APP)
                finishRun(run, success = true, message = formatTarget(run.target, true))
                return
            }
            clickNode(nodes[effortIdx])
            advance(run, Phase.AGY_APP_WAIT_EFFORT_SHEET, now)
            handler.postDelayed(stepPollRunnable, 160L)
            return
        }
        handler.postDelayed(stepPollRunnable, 80L)
    }

    private fun stepAgyAppEffortSheet(run: ActiveRun, snapshot: WindowSnapshot, now: Long) {
        val nodes = snapshot.allNodes
        val onEffortSheet = nodes.any { it.desc.equals("Back", ignoreCase = true) } &&
            nodes.any { it.text.equals("Higher effort thinks longer before answering.", ignoreCase = true) }
        if (!onEffortSheet) {
            handler.postDelayed(stepPollRunnable, 80L)
            return
        }
        val levelNode = nodes.firstOrNull { node ->
            node.text.isNotEmpty() && AiModelParsing.thinkingMatches(node.text, run.target.thinking)
        }
        if (levelNode != null) {
            clickNode(levelNode)
            handler.postDelayed({ dismissSheetIfOpen(AiSurface.ANTIGRAVITY_APP) }, 260L)
            finishRun(run, success = true, message = formatTarget(run.target, true))
            return
        }
        finishRun(run, success = false, message = service.getString(R.string.ai_model_not_found, run.target.thinking))
    }

    private fun stepAgyWebModelSheet(run: ActiveRun, snapshot: WindowSnapshot, now: Long) {
        val nodes = snapshot.allNodes
        val modelHeaderIdx = nodes.indexOfFirst { it.text.equals("Model", ignoreCase = true) }
        if (modelHeaderIdx < 0) {
            handler.postDelayed(stepPollRunnable, 80L)
            return
        }
        val rowNode = nodes.drop(modelHeaderIdx + 1).firstOrNull { node ->
            val extracted = AiModelParsing.extractAntigravityWebModelName(node.text) ?: return@firstOrNull false
            AiModelParsing.modelMatches(extracted, run.target.model)
        }
        if (rowNode == null) {
            finishRun(run, success = false, message = service.getString(R.string.ai_model_not_found, run.target.model))
            return
        }
        clickNode(rowNode)
        if (!run.needThinking) {
            finishRun(run, success = true, message = formatTarget(run.target, false))
            return
        }
        advance(run, Phase.AGY_WEB_WAIT_EFFORT_SHEET, now)
        handler.postDelayed(stepPollRunnable, 160L)
    }

    private fun stepAgyWebEffortSheet(run: ActiveRun, snapshot: WindowSnapshot, now: Long) {
        val nodes = snapshot.allNodes
        val effortHeaderIdx = nodes.indexOfFirst { it.text.equals("Thinking effort", ignoreCase = true) }
        if (effortHeaderIdx < 0) {
            handler.postDelayed(stepPollRunnable, 80L)
            return
        }
        val levelNode = nodes.drop(effortHeaderIdx + 1).firstOrNull { node ->
            node.text.isNotEmpty() && AiModelParsing.thinkingMatches(node.text, run.target.thinking)
        }
        if (levelNode != null) {
            clickNode(levelNode)
            finishRun(run, success = true, message = formatTarget(run.target, true))
            return
        }
        finishRun(run, success = false, message = service.getString(R.string.ai_model_not_found, run.target.thinking))
    }

    private fun stepRefreshMenu(run: ActiveRun, snapshot: WindowSnapshot, now: Long) {
        when (run.surface) {
            AiSurface.GEMINI_APP, AiSurface.GEMINI_WEB -> {
                val menuNodes = geminiMenuNodes(snapshot)
                if (menuNodes.isEmpty()) {
                    handler.postDelayed(stepPollRunnable, 80L)
                    return
                }
                val thinkingRow = menuNodes.firstOrNull {
                    it.bestLabel.equals("Thinking level", ignoreCase = true) ||
                        it.text.startsWith("Thinking level", ignoreCase = true)
                }
                if (thinkingRow != null) {
                    clickNode(thinkingRow)
                    advance(run, Phase.REFRESH_WAIT_SUBMENU, now)
                    handler.postDelayed(stepPollRunnable, 200L)
                } else {
                    dismissCurrentMenu(run.surface)
                    finishRun(run, success = true, message = null)
                }
            }
            AiSurface.ANTIGRAVITY_APP -> {
                val nodes = snapshot.allNodes
                if (nodes.none { it.text.equals("Select model", ignoreCase = true) }) {
                    handler.postDelayed(stepPollRunnable, 80L)
                    return
                }
                val effortRow = nodes.firstOrNull { it.text.equals("Effort", ignoreCase = true) }
                if (effortRow != null) {
                    clickNode(effortRow)
                    advance(run, Phase.REFRESH_WAIT_SUBMENU, now)
                    handler.postDelayed(stepPollRunnable, 200L)
                } else {
                    dismissCurrentMenu(run.surface)
                    finishRun(run, success = true, message = null)
                }
            }
            AiSurface.ANTIGRAVITY_WEB, AiSurface.ANTIGRAVITY_PWA -> {
                val nodes = snapshot.allNodes
                val modelIdx = nodes.indexOfFirst { it.text.equals("Model", ignoreCase = true) }
                if (modelIdx < 0) {
                    handler.postDelayed(stepPollRunnable, 80L)
                    return
                }
                // Scrape models, then open a thinking-capable model to scrape Thinking effort levels.
                val firstThinkingRow = nodes.drop(modelIdx + 1).firstOrNull { node ->
                    val name = AiModelParsing.extractAntigravityWebModelName(node.text) ?: return@firstOrNull false
                    !name.startsWith("Orchestrator", ignoreCase = true) &&
                        !node.text.startsWith("View Usage", ignoreCase = true) &&
                        !node.text.startsWith("Google AI", ignoreCase = true)
                }
                if (firstThinkingRow != null) {
                    clickNode(firstThinkingRow)
                    advance(run, Phase.REFRESH_WAIT_SUBMENU, now)
                    handler.postDelayed(stepPollRunnable, 200L)
                } else {
                    dismissCurrentMenu(run.surface)
                    finishRun(run, success = true, message = null)
                }
            }
        }
    }

    private fun stepRefreshSubmenu(run: ActiveRun, snapshot: WindowSnapshot, now: Long) {
        val ready = when (run.surface) {
            AiSurface.GEMINI_APP, AiSurface.GEMINI_WEB ->
                findGeminiThinkingLevelNode(geminiMenuNodes(snapshot), "High") != null
            AiSurface.ANTIGRAVITY_APP ->
                snapshot.allNodes.any { it.text.equals("Higher effort thinks longer before answering.", ignoreCase = true) } &&
                    snapshot.allNodes.any { it.desc.equals("Back", ignoreCase = true) }
            AiSurface.ANTIGRAVITY_WEB, AiSurface.ANTIGRAVITY_PWA ->
                snapshot.allNodes.any { it.text.equals("Thinking effort", ignoreCase = true) }
        }
        if (ready || now - run.phaseEnteredAtMs > 1200L) {
            passiveScrape(snapshot)
            dismissCurrentMenu(run.surface)
            finishRun(run, success = true, message = null)
            return
        }
        handler.postDelayed(stepPollRunnable, 80L)
    }

    private fun dismissCurrentMenu(surface: AiSurface) {
        when (surface) {
            AiSurface.GEMINI_APP, AiSurface.GEMINI_WEB -> {
                // Tap safe margin to close dropdown without navigating back out of Gemini.
                val snapshot = captureSnapshot()
                val popup = snapshot?.popupWindow
                if (popup != null) {
                    val r = Rect().also(popup::getBoundsInScreen)
                    tapPoint((r.right + 80).coerceAtMost(1240), r.top + 80)
                } else {
                    tapPoint(1160, 500)
                }
            }
            AiSurface.ANTIGRAVITY_APP -> dismissSheetIfOpen(surface)
            AiSurface.ANTIGRAVITY_WEB, AiSurface.ANTIGRAVITY_PWA -> {
                val snapshot = captureSnapshot()
                val close = snapshot?.allNodes?.firstOrNull { it.desc.equals("Close", ignoreCase = true) }
                if (close != null) clickNode(close) else tapPoint(640, 420)
            }
        }
    }

    private fun dismissSheetIfOpen(surface: AiSurface) {
        val snapshot = captureSnapshot() ?: return
        if (snapshot.surface != surface) return
        val close = snapshot.allNodes.firstOrNull {
            it.desc.equals("Close", ignoreCase = true) || it.desc.equals("Close sheet", ignoreCase = true)
        }
        if (close != null) clickNode(close)
    }

    private fun advance(run: ActiveRun, next: Phase, now: Long) {
        run.phase = next
        run.phaseEnteredAtMs = now
        run.lastActionAtMs = now
    }

    private fun finishRun(run: ActiveRun, success: Boolean, message: String?) {
        if (activeRun !== run) return
        Log.d(TAG, "finishRun: surface=${run.surface} phase=${run.phase} success=$success msg=$message")
        activeRun = null
        handler.removeCallbacks(stepPollRunnable)
        if (success && run.phase != Phase.REFRESH_WAIT_MENU && run.phase != Phase.REFRESH_WAIT_SUBMENU) {
            cachedSurface = run.surface
            cachedState = AiCurrentState(
                model = run.target.model,
                thinking = if (run.needThinking) run.target.thinking else null,
                rawLabel = formatTarget(run.target, run.needThinking),
            )
        }
        if (!run.silent && !message.isNullOrBlank()) {
            val toastText = if (success) service.getString(R.string.ai_model_selected, message) else message
            Toast.makeText(service, toastText, Toast.LENGTH_SHORT).show()
        }
        run.onDone?.invoke(success, message)
    }

    private fun cancelRun(reason: String?) {
        val run = activeRun ?: return
        activeRun = null
        handler.removeCallbacks(stepPollRunnable)
        run.onDone?.invoke(false, reason)
    }

    private fun passiveScrape(snapshot: WindowSnapshot) {
        val family = snapshot.surface.family
        when (snapshot.surface) {
            AiSurface.GEMINI_APP, AiSurface.GEMINI_WEB -> {
                val menuNodes = geminiMenuNodes(snapshot)
                if (menuNodes.isEmpty()) return
                val texts = menuNodes.mapNotNull { it.bestLabel.takeIf { s -> s.isNotEmpty() } }
                val locked = menuNodes.filter { !it.enabled }.map { it.bestLabel }.toSet()
                val (models, thinking) = AiModelParsing.scrapeGeminiMenu(texts, locked)
                if (models != null || thinking != null) {
                    AiModelCatalogStore.mergeDiscovered(service, family, models, thinking)
                }
            }
            AiSurface.ANTIGRAVITY_APP -> {
                val texts = snapshot.allNodes.mapNotNull { it.bestLabel.takeIf { s -> s.isNotEmpty() } }
                val (models, thinking) = AiModelParsing.scrapeAntigravityAppSheet(texts)
                if (models != null || thinking != null) {
                    val backIdx = texts.indexOfFirst { it.equals("Back", ignoreCase = true) }
                    val effortModel = if (thinking != null && backIdx >= 0) texts.getOrNull(backIdx + 1) else null
                    AiModelCatalogStore.mergeDiscovered(service, family, models, thinking, forModelName = effortModel)
                }
            }
            AiSurface.ANTIGRAVITY_WEB, AiSurface.ANTIGRAVITY_PWA -> {
                val texts = snapshot.allNodes.mapNotNull { it.bestLabel.takeIf { s -> s.isNotEmpty() } }
                val (models, thinking) = AiModelParsing.scrapeAntigravityWebSheet(texts)
                if (models != null || thinking != null) {
                    val effortIdx = texts.indexOfFirst { it.equals("Thinking effort", ignoreCase = true) }
                    val effortModel = if (thinking != null && effortIdx > 0) texts.getOrNull(effortIdx - 1) else null
                    AiModelCatalogStore.mergeDiscovered(service, family, models, thinking, forModelName = effortModel)
                }
            }
        }
    }

    private fun alreadyMatches(
        surface: AiSurface,
        current: AiCurrentState?,
        target: AiSelectionTarget,
        needThinking: Boolean = true,
    ): Boolean {
        if (current?.model == null) return false
        if (!AiModelParsing.modelMatches(current.model, target.model)) return false
        if (!needThinking) return true
        // On Antigravity app, current thinking is visible right on the composer pill ("Neon Medium 11%").
        // On Gemini app/web, "Gemini Neon" implies Low thinking and "Neon High" implies High thinking.
        return AiModelParsing.thinkingMatches(current.thinking, target.thinking)
    }

    private fun readCurrentState(snapshot: WindowSnapshot): AiCurrentState? {
        val trigger = findTriggerNode(snapshot) ?: return null
        return when (snapshot.surface) {
            AiSurface.GEMINI_APP, AiSurface.GEMINI_WEB -> AiModelParsing.parseGeminiHeader(trigger.bestLabel)
            AiSurface.ANTIGRAVITY_WEB, AiSurface.ANTIGRAVITY_PWA -> AiModelParsing.parseAntigravityWebTrigger(trigger.bestLabel)
            AiSurface.ANTIGRAVITY_APP -> {
                val combined = combinedTextForNode(trigger)
                AiModelParsing.parseAntigravityAppPill(combined)
            }
        }
    }

    private fun findTriggerNode(snapshot: WindowSnapshot): FlatNode? {
        return when (snapshot.surface) {
            AiSurface.GEMINI_APP -> {
                // Header sits in the top toolbar (y < 460) and parses as a Gemini model/thinking label.
                snapshot.mainNodes.firstOrNull { node ->
                    node.bounds.top in 80..420 &&
                        node.text.isNotEmpty() &&
                        AiModelParsing.parseGeminiHeader(node.text) != null
                }
            }
            AiSurface.GEMINI_WEB -> {
                snapshot.mainNodes.firstOrNull { node ->
                    node.desc.startsWith("Open mode picker", ignoreCase = true)
                }
            }
            AiSurface.ANTIGRAVITY_WEB, AiSurface.ANTIGRAVITY_PWA -> {
                snapshot.mainNodes.firstOrNull { node ->
                    node.desc.startsWith("Select model, current:", ignoreCase = true) ||
                        node.bestLabel.equals("No Model Selected", ignoreCase = true)
                }
            }
            AiSurface.ANTIGRAVITY_APP -> {
                // Composer model pill sits below screen midline and displays model + effort (e.g., "Neon Medium 11%").
                val catalog = AiModelCatalogStore.catalog(service, AiFamily.ANTIGRAVITY_APP)
                val modelKeywords = catalog.models.map { AiModelParsing.canonicalModel(it.displayName) } +
                    listOf("neon", "carbon", "helium", "hydrogen", "orchestrator", "claude", "opus", "sonnet")
                snapshot.mainNodes.firstOrNull { node ->
                    if (node.bounds.top < 800) return@firstOrNull false
                    val text = combinedTextForNode(node).lowercase(Locale.ROOT)
                    if (text.isEmpty() || text.length > 64) return@firstOrNull false
                    val hasModelWord = modelKeywords.any { kw -> kw.isNotEmpty() && kw in text }
                    val hasEffortOrPct = Regex("""\b(low|medium|high|extra)\b|\d{1,3}%""").containsMatchIn(text)
                    (hasModelWord && (hasEffortOrPct || node.clickable)) || text == "select model"
                }
            }
        }
    }

    private fun combinedTextForNode(node: FlatNode): String {
        val direct = node.bestLabel
        if (direct.isNotEmpty() && direct.contains(' ')) return direct
        val parts = mutableListOf<String>()
        fun walk(info: AccessibilityNodeInfo, depth: Int) {
            if (depth > 3 || parts.size >= 6) return
            val label = info.contentDescription?.toString()?.trim().orEmpty()
                .ifEmpty { info.text?.toString()?.trim().orEmpty() }
            if (label.isNotEmpty() && label !in parts) parts.add(label)
            for (i in 0 until info.childCount) {
                val ch = info.getChild(i) ?: continue
                walk(ch, depth + 1)
            }
        }
        walk(node.info, 0)
        return parts.joinToString(" ").ifEmpty { direct }
    }

    private fun geminiMenuNodes(snapshot: WindowSnapshot): List<FlatNode> {
        return when (snapshot.surface) {
            AiSurface.GEMINI_APP -> snapshot.popupNodes
            AiSurface.GEMINI_WEB -> {
                val knownModels = AiModelCatalogStore.catalog(service, AiFamily.GEMINI).models
                    .map { it.displayName.lowercase(Locale.ROOT) }
                    .toSet()
                snapshot.allNodes.filter { node ->
                    val l = node.bestLabel.lowercase(Locale.ROOT)
                    l.startsWith("auto") || l.contains("adapts to your needs") ||
                        l.contains("everyday help") || l.contains("deeper analysis") ||
                        l.contains("code & complex work") || l.startsWith("thinking level") ||
                        l.startsWith("low ") || l == "low" || l.startsWith("medium ") || l == "medium" ||
                        l.startsWith("high ") || l == "high" || l.startsWith("selected ") ||
                        l.contains("fast and efficient") || l.contains("balanced depth") || l.contains("extra thorough") ||
                        l in knownModels
                }
            }
            else -> emptyList()
        }
    }

    private fun isGeminiMenuOpen(snapshot: WindowSnapshot): Boolean {
        return when (snapshot.surface) {
            AiSurface.GEMINI_APP -> snapshot.popupWindow != null && snapshot.popupNodes.isNotEmpty()
            AiSurface.GEMINI_WEB -> geminiMenuNodes(snapshot).any {
                val l = it.bestLabel.lowercase(Locale.ROOT)
                l.contains("adapts to your needs") || l.contains("everyday help") || l.contains("deeper analysis")
            }
            else -> false
        }
    }

    private fun findGeminiModelNode(menuNodes: List<FlatNode>, targetModel: String): FlatNode? {
        val targetLower = targetModel.trim().lowercase(Locale.ROOT)
        return menuNodes.firstOrNull { node ->
            val raw = node.bestLabel.removePrefix("Selected ").trim()
            val lower = raw.lowercase(Locale.ROOT)
            when {
                lower == targetLower -> true
                targetLower == "auto" && (lower == "auto" || lower.startsWith("auto ")) -> true
                lower.endsWith(" $targetLower") && !lower.startsWith("thinking") -> true
                else -> false
            }
        }
    }

    private fun findGeminiThinkingLevelNode(menuNodes: List<FlatNode>, targetThinking: String): FlatNode? {
        val targetCanon = AiModelParsing.canonicalThinking(targetThinking)
        return menuNodes.firstOrNull { node ->
            val raw = node.bestLabel.removePrefix("Selected ").trim()
            val lower = raw.lowercase(Locale.ROOT)
            if (lower.startsWith("thinking level")) return@firstOrNull false
            val firstWord = lower.substringBefore(' ').trim()
            AiModelParsing.canonicalThinking(firstWord) == targetCanon &&
                (lower == firstWord || lower.contains("fast and efficient") ||
                    lower.contains("balanced depth") || lower.contains("extra thorough"))
        }
    }

    private fun geminiFallbackModelY(rect: Rect, targetModel: String): Int? = when (targetModel.lowercase(Locale.ROOT)) {
        "auto" -> rect.top + 115
        "helium" -> rect.top + 295
        "neon" -> rect.top + 485
        "carbon" -> rect.top + 665
        else -> null
    }

    private fun geminiFallbackThinkingY(rect: Rect, targetThinking: String): Int? =
        when (AiModelParsing.canonicalThinking(targetThinking)) {
            "low" -> rect.bottom - 485
            "medium" -> rect.bottom - 305
            "high", "extra_high" -> rect.bottom - 127
            else -> null
        }

    private fun captureSnapshot(): WindowSnapshot? {
        val allWindows = service.windows ?: return null
        val appWindows = allWindows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val focused = appWindows.filter { it.isActive || it.isFocused }.maxByOrNull { it.layer }
            ?: appWindows.maxByOrNull { it.layer }
            ?: return null
        val focusedRoot = focused.root ?: return null
        val pkg = focusedRoot.packageName?.toString().orEmpty()
        if (pkg.isEmpty() || pkg == service.packageName) return null
        // Non-AI apps can never be one of the supported surfaces: skip copying their tree.
        if (!isCandidateAiPackage(pkg)) return null

        val mainNodes = flattenTree(focusedRoot, focused.id, isPopup = false)
        val focusedBounds = Rect().also(focused::getBoundsInScreen)

        // Find any popup/sheet window belonging to the same app sitting above the focused window.
        val popupWindow = appWindows.asSequence()
            .filter { it.id != focused.id && it.layer > focused.layer }
            .sortedByDescending { it.layer }
            .firstOrNull { win ->
                val b = Rect().also(win::getBoundsInScreen)
                val samePkg = win.root?.packageName?.toString() == pkg
                val isPopupTitle = win.title?.toString()?.contains("Pop-Up", ignoreCase = true) == true
                Rect.intersects(focusedBounds, b) && (samePkg || isPopupTitle)
            }
        val popupNodes = popupWindow?.root?.let { flattenTree(it, popupWindow.id, isPopup = true) }.orEmpty()

        val urlBarTexts = mutableListOf<String>()
        val viewIds = HashSet<String>()
        val labels = mutableListOf<String>()
        var hasUrlBar = false

        for (node in mainNodes) {
            if (node.id.isNotEmpty()) {
                viewIds.add(node.id)
                if (AiSurfaceDetector.isAddressBarId(node.id)) {
                    hasUrlBar = true
                    if (node.text.isNotEmpty()) urlBarTexts.add(node.text)
                }
            }
            val lbl = node.bestLabel
            if (lbl.isNotEmpty()) {
                val isKeyMarker = lbl.startsWith("Open mode picker", ignoreCase = true) ||
                    lbl.startsWith("Select model, current:", ignoreCase = true) ||
                    lbl.equals("No Model Selected", ignoreCase = true)
                if (labels.size < 120 || isKeyMarker) labels.add(lbl)
            }
        }

        // If a modal bottom sheet owns focus above the main browser window, also check underlying same-pkg windows for URL bar.
        if (!hasUrlBar && AiSurfaceDetector.isBrowserPackage(pkg)) {
            for (win in appWindows) {
                if (win.id == focused.id || win.layer >= focused.layer) continue
                val underRoot = win.root ?: continue
                if (underRoot.packageName?.toString() != pkg) continue
                val underNodes = flattenTree(underRoot, win.id, isPopup = false, limit = 250)
                for (n in underNodes) {
                    if (AiSurfaceDetector.isAddressBarId(n.id)) {
                        hasUrlBar = true
                        if (n.text.isNotEmpty()) urlBarTexts.add(n.text)
                    }
                }
                if (hasUrlBar) break
            }
        }

        val info = SurfaceWindowInfo(
            packageName = pkg,
            windowTitle = focused.title?.toString().orEmpty(),
            urlBarTexts = urlBarTexts,
            viewIds = viewIds,
            labels = labels,
            hasUrlBar = hasUrlBar,
        )
        val surface = AiSurfaceDetector.detect(info) ?: return null
        return WindowSnapshot(surface, focused, popupWindow, mainNodes, popupNodes)
    }

    private fun isRealNonAiForeground(): Boolean {
        val allWindows = service.windows ?: return false
        val focused = allWindows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isActive || it.isFocused) }
            .maxByOrNull { it.layer } ?: return false
        val pkg = focused.root?.packageName?.toString().orEmpty()
        return pkg.isNotEmpty() && pkg != service.packageName && pkg != AiSurfaceDetector.PKG_BARD_STUB
    }

    private fun flattenTree(
        root: AccessibilityNodeInfo,
        windowId: Int,
        isPopup: Boolean,
        limit: Int = MAX_NODES,
    ): List<FlatNode> {
        val out = ArrayList<FlatNode>(128)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty() && out.size < limit) {
            val info = queue.removeFirst()
            val text = info.text?.toString()?.trim().orEmpty()
            val desc = info.contentDescription?.toString()?.trim().orEmpty()
            val id = info.viewIdResourceName.orEmpty()
            val bounds = Rect().also(info::getBoundsInScreen)
            if (text.isNotEmpty() || desc.isNotEmpty() || id.isNotEmpty() || info.isClickable) {
                out.add(
                    FlatNode(
                        info = info,
                        text = text,
                        desc = desc,
                        id = id,
                        bounds = bounds,
                        clickable = info.isClickable,
                        enabled = info.isEnabled,
                        windowId = windowId,
                        isPopupWindow = isPopup,
                    ),
                )
            }
            val count = info.childCount
            for (i in 0 until count) {
                if (out.size + queue.size >= limit) break
                val child = info.getChild(i) ?: continue
                if (!child.isVisibleToUser) continue
                queue.add(child)
            }
        }
        return out
    }

    private fun clickNode(node: FlatNode): Boolean {
        var cur: AccessibilityNodeInfo? = node.info
        var depth = 0
        while (cur != null && depth < 5) {
            val canClick = cur.isEnabled && (cur.isClickable || cur.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
            if (canClick && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            cur = cur.parent
            depth++
        }
        if (!node.bounds.isEmpty) {
            return tapPoint(node.bounds.centerX(), node.bounds.centerY())
        }
        return false
    }

    private fun tapPoint(x: Int, y: Int): Boolean {
        if (x < 0 || y < 0) return false
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 35L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return service.dispatchGesture(gesture, null, null)
    }

    private fun formatTarget(target: AiSelectionTarget, includeThinking: Boolean): String =
        if (includeThinking) "${target.model} · ${target.thinking}" else target.model

    companion object {
        private const val TAG = "AiModelController"
        private const val PASSIVE_EVENT_COALESCE_MS = 200L
        private const val PASSIVE_EVENT_MAX_WAIT_MS = 400L
        private const val MAX_NODES = 1_200
        private const val PHASE_TIMEOUT_MS = 2_800L
        private const val AUTO_APPLY_DEBOUNCE_MS = 220L
        private const val AUTO_APPLY_RECHECK_MS = 260L
        private const val AUTO_APPLY_MAX_UNREAD_TRIES = 12
    }
}
