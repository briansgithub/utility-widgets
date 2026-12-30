package com.floatplay.overlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.InputMethod
import android.annotation.TargetApi
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import com.floatplay.overlay.MacroOverlay.Control

class MacroAccessibilityService : AccessibilityService(), SharedPreferences.OnSharedPreferenceChangeListener {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var rotationObserver: DisplayRotationObserver
    private lateinit var overlay: MacroOverlay
    private lateinit var snippetOverlay: MacroOverlay
    private lateinit var speakOverlay: HoverSpeakOverlay
    private lateinit var speakController: HoverSpeakController
    private lateinit var aiModelController: AiModelController
    private lateinit var playback: MacroPlayback
    private lateinit var batch: MacroBatch
    private lateinit var store: MacroStore
    private var saved = emptyList<MacroPreset>()
    private var snippets: List<MacroSnippet>? = null
    private var inputComposing = false
    private var inputSelStart = -1
    private var inputSelEnd = -1
    private var storeAvailable = true
    private var selected: String? = null
    private var draft: MacroRecording? = null
    private var editPresetId: String? = null
    private var addToPresetId: String? = null
    private var capture: Capture? = null
    private var aim: Aim? = null
    private var marking: Marking? = null
    private var runChoice: Choice? = null
    private var runItem: MacroItem? = null
    private var macrosActive = false
    private var snippetsActive = false
    private var speakActive = false
    private val active get() = macrosActive || snippetsActive || speakActive
    private var collapsed = true
    private var teaching = false
    private var teachGeneration = 0
    private var runningBatch = false
    private var status: String? = null
    private var preview: MacroPlayback.Preview? = null
    private val refresh = Runnable { refreshTargets() }

    override fun onServiceConnected() {
        if (::overlay.isInitialized) return
        val windowManager = getSystemService(WindowManager::class.java)
        rotationObserver = DisplayRotationObserver(this, windowManager, ::onDisplayMetricsChanged)
        rotationObserver.register()
        overlay = MacroOverlay(this, OverlayService.WIDGET_MACROS)
        snippetOverlay = MacroOverlay(this, OverlayService.WIDGET_SNIPPETS) {
            if (marking != null) refreshTargets()
        }
        speakOverlay = HoverSpeakOverlay(
            context = this,
            onHover = { x, y -> speakController.previewAt(x, y) },
            onHoverEnd = {
                speakOverlay.bubbleCenter()?.let { (cx, cy) ->
                    speakController.previewAt(cx, cy, autoClearMs = 1200L)
                }
            },
            onTap = { x, y -> speakController.trigger(x, y) },
            spokes = ::speakSpokes,
        )
        speakController = HoverSpeakController(this, handler, speakOverlay, ::activeSpeakRoot)
        aiModelController = AiModelController(this, handler).also { it.attach() }
        store = MacroStore(this)
        saved = try {
            store.load()
        } catch (_: Exception) {
            storeAvailable = false
            emptyList()
        }
        reloadSnippets()
        selected = getSharedPreferences("macro_overlay", MODE_PRIVATE).getString("selected", null)
        playback = MacroPlayback(this, handler, { screen() }, ::showPlayback) { points ->
            overlay.blocksGesture(points) || snippetOverlay.blocksGesture(points)
        }
        batch = MacroBatch(handler, { screen() }, playback, { line ->
            status = line
            render()
        }, ::batchFinished)
        ToolSettings.prefs(this).registerOnSharedPreferenceChangeListener(this)
        sync()
    }

    override fun onSharedPreferenceChanged(prefs: SharedPreferences?, key: String?) {
        when (key) {
            OverlayService.KEY_MACROS_ENABLED, OverlayService.KEY_SNIPPETS_ENABLED, OverlayService.KEY_SPEAK_ENABLED -> sync()
            "macros_size", "macros_color" -> render()
            "snippets_size", "snippets_color" -> renderSnippets()
            "speak_size", "speak_color" -> if (speakActive) speakOverlay.show()
            MacroStore.SNIPPETS_REVISION -> reloadSnippets()
        }
    }

    private fun sync() {
        val prefs = ToolSettings.prefs(this)
        val allowed = overlayAllowed()
        val macros = allowed && prefs.getBoolean(OverlayService.KEY_MACROS_ENABLED, false)
        val showSnippets = allowed && prefs.getBoolean(OverlayService.KEY_SNIPPETS_ENABLED, false)
        val showSpeak = allowed && prefs.getBoolean(OverlayService.KEY_SPEAK_ENABLED, false)
        if (macros != macrosActive) {
            macrosActive = macros
            if (macros) {
                collapsed = true
                render()
            } else {
                cancelOperations(keepRecording = false)
                handler.removeCallbacks(refresh)
                overlay.clear()
            }
        }
        if (showSnippets != snippetsActive) {
            snippetsActive = showSnippets
            if (showSnippets) renderSnippets()
            else {
                snippetOverlay.clear()
                if (marking != null) refreshTargets()
            }
        }
        if (showSpeak != speakActive) {
            speakActive = showSpeak
            if (showSpeak) speakOverlay.show()
            else {
                speakController.cancel()
                speakOverlay.clear()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::rotationObserver.isInitialized) rotationObserver.onConfigurationChanged()
    }

    private fun onDisplayMetricsChanged() {
        if (macrosActive) {
            cancelOperations(keepRecording = true)
            overlay.clear()
            render()
        }
        if (snippetsActive) {
            snippetOverlay.reposition()
        }
        if (speakActive) {
            speakController.cancel()
            speakOverlay.reposition()
        }
    }

    override fun onInterrupt() {
        if (active) deactivate()
    }

    // Android invalidates the overlay window token at unbind, before onDestroy;
    // stop pending playback callbacks here so none can add a window afterwards.
    override fun onUnbind(intent: Intent?): Boolean {
        if (::rotationObserver.isInitialized) rotationObserver.unregister()
        if (::aiModelController.isInitialized) aiModelController.detach()
        if (::overlay.isInitialized) {
            ToolSettings.prefs(this).unregisterOnSharedPreferenceChangeListener(this)
            deactivate()
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (::rotationObserver.isInitialized) rotationObserver.unregister()
        if (::aiModelController.isInitialized) aiModelController.detach()
        if (::overlay.isInitialized) {
            ToolSettings.prefs(this).unregisterOnSharedPreferenceChangeListener(this)
            deactivate()
        }
        super.onDestroy()
    }

    private fun deactivate() {
        macrosActive = false
        snippetsActive = false
        speakActive = false
        cancelOperations(keepRecording = false)
        speakController.cancel()
        handler.removeCallbacks(refresh)
        overlay.clear()
        snippetOverlay.clear()
        speakOverlay.clear()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !::overlay.isInitialized) return
        if (event.packageName?.toString() == packageName) return
        if (::aiModelController.isInitialized && overlayAllowed()) {
            aiModelController.onAccessibilityEvent(event)
        }
        if (!active) {
            sync()
            return
        }
        if (!overlayAllowed()) {
            deactivate()
            return
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            speakController.onForegroundWindowChanged(event.packageName?.toString())
        }
        if (!macrosActive) return
        val currentCapture = capture
        if (currentCapture != null && aim == null && !teaching && event.eventType in recordableEvents) {
            record(event, currentCapture)
        }
        if (capture == null && aim == null && marking == null && !playback.active && !runningBatch) return
        val activeWindowEvent = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED && windows.any {
                it.id == event.windowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION
            })
        if (activeWindowEvent) {
            refreshTargets()
        } else if ((capture != null || aim != null || marking != null) && event.packageName != null) {
            if (!handler.hasCallbacks(refresh)) handler.postDelayed(refresh, 105L)
        }
    }

    private fun screen(includePopup: Boolean = true): MacroScreen? {
        if (!active || !overlayAllowed() || getSystemService(KeyguardManager::class.java).isKeyguardLocked) return null
        val windows = windows
        if (windows.any { it.isActive && it.type == AccessibilityWindowInfo.TYPE_SYSTEM }) return null
        val apps = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val focusedApp = apps.filter { it.isActive || it.isFocused }.maxByOrNull { it.layer } ?: return null
        val focusedRoot = focusedApp.root ?: return null
        val foregroundPackage = focusedRoot.packageName?.toString().orEmpty()
        if (foregroundPackage.isEmpty() || foregroundPackage == packageName) return null

        // Compose popups can appear above their app while keyboard focus stays on the parent window.
        val popup = if (includePopup) {
            val focusedBounds = Rect().also(focusedApp::getBoundsInScreen)
            apps.asSequence()
                .filter { it.layer > focusedApp.layer }
                .sortedByDescending { it.layer }
                .firstNotNullOfOrNull { window ->
                    val bounds = Rect().also(window::getBoundsInScreen)
                    if (!Rect.intersects(focusedBounds, bounds)) null
                    else window.root?.takeIf { it.packageName?.toString() == foregroundPackage }?.let { window to it }
                }
        } else null
        val (app, root) = popup ?: (focusedApp to focusedRoot)
        val frame = MacroScreen(app, root)
        if (!frame.scope.browser || frame.scope.origin != null) return frame
        // A popup may temporarily own focus above the browser chrome.
        val under = apps.firstNotNullOfOrNull { window ->
            if (window.id == app.id || window.layer >= app.layer) null else
                window.root?.takeIf { it.packageName == root.packageName }?.let { MacroScreen(window, it).scope.origin }
        }
        return if (under == null) frame else MacroScreen(app, root, under)
    }

    private fun render() {
        if (!macrosActive) return
        if (collapsed) {
            overlay.bubble({ collapsed = false; render() }, ::hideAll)
            return
        }
        val stop = Control("Stop", run = ::stop)
        val stepping = preview
        val picking = aim
        val recording = capture
        val selecting = marking
        when {
            stepping != null && stepping.bounds != null -> {
                overlay.panel("Step ${stepping.index + 1} of ${stepping.total}", stepping.summary, buildList {
                    add(Control("Next", primary = true, run = playback::next))
                    if (!runningBatch) add(Control("Replace", "Replace highlighted step", run = {
                        val choice = runChoice ?: return@Control
                        val item = runItem
                        playback.stop()
                        preview = null
                        overlay.highlight()
                        replace(choice, stepping.index, item)
                    }))
                    add(stop)
                })
            }
            playback.active || runningBatch -> overlay.panel("Playing macro", status, listOf(stop))
            teaching -> overlay.panel("Teach gesture", "Tap, hold, or swipe on the highlighted control.", listOf(stop))
            picking != null -> overlay.panel(picking.title, picking.preview?.title ?: "Drag the pointer onto a target, then tap it.",
                listOf(stop))
            recording != null -> {
                val count = recording.steps.size
                val title = if (recording.replacement == null) "● Recording · $count ${if (count == 1) "step" else "steps"}" else "Replace step"
                overlay.panel(title, recording.steps.lastOrNull()?.summary ?: "Perform the actions in the app.",
                    listOf(
                        Control("Teach tap", run = { teachControl(MacroAction.TAP) }),
                        Control("Teach hold", run = { teachControl(MacroAction.HOLD) }),
                        Control("Gesture", "Teach gesture", run = ::teach),
                        stop,
                    ))
            }
            selecting != null -> overlay.panel("Mark items", status ?: "Tap the boxes beside rows. Scroll to find more.",
                listOf(Control("Review (${selecting.items.size})", enabled = selecting.items.isNotEmpty(), primary = true,
                    run = ::reviewBatch), stop))
            else -> {
                val title = if (draft != null) "Unsaved recording" else saved.firstOrNull { it.id == selected }?.name ?: "Macros"
                val ready = draft != null || saved.any { it.id == selected }
                overlay.panel(title, status, listOf(
                    Control("Record", run = { chooseRecordingMode() }),
                    stop.copy(enabled = false),
                    Control("Play", enabled = ready, primary = ready, run = { chooseForRun(PlayMode.ONCE) }),
                    Control("Save", enabled = draft != null && storeAvailable, run = ::saveDraft),
                    Control("Presets", enabled = saved.isNotEmpty(), run = ::choosePreset),
                    Control("Options", enabled = ready, run = ::options),
                )) { collapsed = true; render() }
            }
        }
    }

    private fun renderSnippets() {
        if (!snippetsActive) return
        snippetOverlay.snippetBubble(::snippetSpokes)
    }

    private fun activeSpeakRoot(): AccessibilityNodeInfo? {
        if (!active || !overlayAllowed() || getSystemService(KeyguardManager::class.java).isKeyguardLocked) return null
        val apps = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val focusedApp = apps.filter { it.isActive || it.isFocused }.maxByOrNull { it.layer }
            ?: apps.maxByOrNull { it.layer }
            ?: return null
        return focusedApp.root
    }

    private fun speakSpokes(x: Int, y: Int): List<SnippetWheel.Spoke> {
        val current = ToolSettings.speakMode(this)
        fun modeSpoke(mode: SpeakMode, labelRes: Int, descRes: Int): SnippetWheel.Spoke {
            val base = getString(labelRes)
            val label = if (current == mode) "● $base" else base
            return SnippetWheel.Spoke(label, getString(descRes), secondary = current != mode) {
                ToolSettings.setSpeakMode(this, mode)
                speakController.trigger(x, y, mode)
            }
        }
        return listOf(
            modeSpoke(SpeakMode.SINGLE_ITEM, R.string.speak_mode_single_short, R.string.speak_mode_single),
            modeSpoke(SpeakMode.SAME_SENDER, R.string.speak_mode_sender_short, R.string.speak_mode_sender),
            modeSpoke(SpeakMode.TO_END, R.string.speak_mode_end_short, R.string.speak_mode_end),
            SnippetWheel.Spoke(
                label = getString(R.string.speak_hide_short),
                description = getString(R.string.speak_hide_description),
                secondary = true,
            ) {
                ToolSettings.prefs(this).edit().putBoolean(OverlayService.KEY_SPEAK_ENABLED, false).apply()
            },
        )
    }

    private fun snippetSpokes(): List<SnippetWheel.Spoke> {
        val entries = snippets
        if (entries == null) notice(getString(R.string.snippets_load_error))
        else if (entries.isEmpty()) notice(getString(R.string.snippets_empty))
        return entries.orEmpty().map { snippet ->
            SnippetWheel.Spoke(snippet.name, getString(R.string.snippets_insert_label, snippet.name)) { insertSnippet(snippet) }
        } + SnippetWheel.Spoke(getString(R.string.snippets_manage_short), getString(R.string.snippets_manage), secondary = true,
            run = ::manageSnippets)
    }

    private fun hideAll() {
        OverlayService.clearEnabled(this)
        OverlayService.stop(this)
        if (active) deactivate()
    }

    private fun stop() {
        val hadCapture = capture != null
        val recorded = capture?.steps?.map { it.summary }.orEmpty()
        val wasBusy = playback.active || runningBatch
        cancelOperations(keepRecording = true)
        if (!hadCapture) status = if (wasBusy) "Playback stopped." else null
        render()
        if (recorded.isNotEmpty()) overlay.review("Recorded actions", recorded, "Done") { }
    }

    private fun cancelOperations(keepRecording: Boolean) {
        playback.stop()
        batch.stop()
        if (keepRecording) finishCapture(show = false)
        capture = null
        aim = null
        marking = null
        runChoice = null
        runItem = null
        runningBatch = false
        preview = null
        teaching = false
        teachGeneration++
        overlay.removeCapture()
        overlay.removePointer()
        overlay.clearMarkers()
        overlay.highlight()
    }

    private fun chooseRecordingMode(destination: String? = null) {
        overlay.choose("Start recording on…", listOf("Current screen", "Item I point at")) { index ->
            val frame = screen() ?: return@choose notice("Open the app you want to record.")
            if (index == 0) startCapture(frame, null, destination)
            else point("Choose the starting item", frame) { hit ->
                val current = screen() ?: return@point
                leaveAim()
                startCapture(current, hit.row, destination)
            }
        }
    }

    private fun startCapture(frame: MacroScreen, row: MacroRow?, destination: String?) {
        capture = Capture(frame.scope, MacroBinding(frame, frame.scope.browser && frame.scope.origin == null),
            row?.identity, row?.list?.shape, row?.depth, destination = destination).also { it.remember(frame) }
        status = null
        render()
    }

    private fun record(event: AccessibilityEvent, recording: Capture) {
        if (event.isPassword || event.packageName?.toString() != recording.scope.app) return
        val frame = screen()
        if (frame != null && !recording.binding.matches(frame)) {
            finishCapture()
            return
        }
        val reference = event.source
        val previous = recording.recent.filter { it.frame.windowId == event.windowId }
        val current = listOfNotNull(frame?.takeIf { it.windowId == event.windowId })
        val candidates = current + previous.map { it.frame }
        val direct = if (reference == null) null else candidates.firstNotNullOfOrNull { candidate ->
            candidate.nodeFor(reference)?.let { candidate to it }
        }
        val eventLabel = event.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: event.text.singleOrNull()?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val fresh = current + previous.filter { SystemClock.uptimeMillis() - it.seenAt <= 2_000L }.map { it.frame }
        val observed = direct ?: if (eventLabel == null) null else fresh.firstNotNullOfOrNull { candidate ->
            candidate.nodes.singleOrNull { node ->
                node.label == eventLabel && node.role == event.className?.toString() && !node.info.isEditable
            }?.let { candidate to it }
        }
        frame?.let(recording::remember)
        val (sourceFrame, source) = observed ?: return captureUnavailable(event)
        if (source.info.isPassword || source.info.isEditable) return
        val action = when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> MacroAction.TAP
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> MacroAction.HOLD
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> scrollDirection(event, source, recording) ?: return
            else -> return
        }
        val node = if (action == MacroAction.TAP || action == MacroAction.HOLD) {
            val matchingLabel = if (eventLabel.isNullOrEmpty()) null else sourceFrame.nodes.singleOrNull {
                it.inScope(source) && it.label == eventLabel && it.selector.identifiable
            }
            matchingLabel ?: source
        } else {
            source.parentsAndSelf().firstOrNull { it.actionFor(action) != null } ?: return captureUnavailable(event)
        }
        val step = buildStep(sourceFrame, recording, node, action) ?: return captureUnavailable(event)
        val now = event.eventTime
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && step == recording.steps.lastOrNull() &&
            now - recording.lastScroll < 400L) {
            recording.lastScroll = now
            return
        }
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) recording.lastScroll = now
        appendStep(recording, step)
    }

    private fun scrollDirection(event: AccessibilityEvent, node: MacroNode, recording: Capture): MacroAction? {
        val position = (event.scrollX.takeIf { it >= 0 } ?: 0) to (event.scrollY.takeIf { it >= 0 } ?: 0)
        val previous = recording.scrollPositions.put(node.selector, position)
        val dx = event.scrollDeltaX.takeUnless { it == -1 } ?: previous?.let { position.first - it.first } ?: 0
        val dy = event.scrollDeltaY.takeUnless { it == -1 } ?: previous?.let { position.second - it.second } ?: 0
        return when {
            kotlin.math.abs(dx) > kotlin.math.abs(dy) -> if (dx > 0) MacroAction.RIGHT else MacroAction.LEFT
            dy > 0 -> MacroAction.DOWN
            dy < 0 -> MacroAction.UP
            else -> null
        }
    }

    private fun buildStep(
        frame: MacroScreen,
        recording: Capture,
        node: MacroNode,
        action: MacroAction,
        stroke: MacroStroke? = null,
    ): MacroStep? {
        val identity = recording.item
        val row = identity?.let { item ->
            frame.rows(item.shape, depth = recording.itemDepth).singleOrNull { item.matches(it.identity) }
        }
        val inside = row != null && node.inScope(row.node)
        val useItem = row?.node === node
        val target = when {
            useItem -> node.shape
            inside && identity.title in node.label -> node.shape
            else -> node.selector
        }
        if (!target.identifiable && !useItem && action in setOf(MacroAction.TAP, MacroAction.HOLD)) return null
        val step = MacroStep(action, target, inside, if (inside) null else node.pane(), stroke, useItem)
        return step.takeIf { frame.resolve(step, row).size == 1 }
    }

    private fun captureUnavailable(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) notice("This control could not be recorded. Try Teach gesture.")
    }

    private fun appendStep(recording: Capture, step: MacroStep) {
        if (capture !== recording) return
        recording.steps.add(step)
        val replacement = recording.replacement
        if (replacement != null) {
            val updated = replacement.choice.recording.steps.toMutableList().apply { set(replacement.index, step) }
            draft = replacement.choice.recording.copy(steps = updated)
            editPresetId = replacement.choice.presetId
            capture = null
            status = "Step ${replacement.index + 1} replaced. Save to keep the change."
        } else if (recording.steps.size >= 100) {
            finishCapture(show = false)
            status = "Recorded 100 steps. Save or play the recording."
        }
        render()
    }

    private fun finishCapture(show: Boolean = true) {
        val current = capture ?: return
        capture = null
        status = if (current.steps.isEmpty()) "No actions recorded." else "Review, play, or save this recording."
        if (current.steps.isNotEmpty() && current.replacement == null) {
            draft = MacroRecording(current.scope, current.steps.toList(), current.item?.shape, current.list, current.itemDepth)
            editPresetId = null
            addToPresetId = current.destination
        }
        if (show) render()
    }

    private fun teachControl(action: MacroAction) {
        val currentCapture = capture ?: return
        val frame = screen() ?: return notice("Open the recorded app.")
        point("Point at the control to ${action.display.lowercase()}", frame, nodePicker = true) { hit ->
            val latest = screen() ?: return@point notice("The control is unavailable.")
            val node = latest.nodeFor(hit.node.info) ?: return@point notice("The control changed.")
            val duration = if (action == MacroAction.HOLD) android.view.ViewConfiguration.getLongPressTimeout() + 100L else 50L
            val stroke = MacroStroke(listOf(MacroPoint(0.5f, 0.5f)), duration)
            val step = buildStep(latest, currentCapture, node, action)
                ?: buildStep(latest, currentCapture, node, MacroAction.GESTURE, stroke)
                ?: return@point notice("Choose a uniquely identifiable control.")
            val candidates = latest.resolve(step, if (step.insideItem) {
                currentCapture.item?.let { item ->
                    latest.rows(item.shape, depth = currentCapture.itemDepth).singleOrNull { item.matches(it.identity) }
                }
            } else null)
            val target = candidates.singleOrNull() ?: return@point notice("The control changed.")
            leaveAim()
            teaching = true
            val generation = ++teachGeneration
            val complete: (Boolean) -> Unit = { accepted ->
                handler.postDelayed({
                    if (generation == teachGeneration) {
                        endTeaching()
                        if (accepted) appendStep(currentCapture, step) else notice("The app did not accept the action.")
                    }
                }, 350L)
            }
            if (step.stroke == null) complete(target.actionFor(action)?.let(target.info::performAction) == true)
            else if (!playback.gesture(step.stroke, target.bounds, complete)) complete(false)
        }
    }

    private fun teach() {
        val currentCapture = capture ?: return
        val frame = screen() ?: return notice("Open the recorded app.")
        point("Choose a gesture anchor", frame, nodePicker = true) { hit ->
            val selected = hit.node
            leaveAim()
            teaching = true
            render()
            overlay.highlight(selected.bounds)
            val generation = ++teachGeneration
            overlay.captureGesture(cancel = {
                if (generation == teachGeneration) endTeaching()
            }) { points, duration ->
                if (generation != teachGeneration || capture !== currentCapture) return@captureGesture
                val latest = screen()
                val bounds = selected.bounds
                val fresh = latest?.nodeFor(selected.info)
                if (latest == null || fresh == null || !currentCapture.binding.matches(latest) ||
                    fresh.bounds != bounds || fresh.selector != selected.selector ||
                    !bounds.contains(points.first().x.toInt(), points.first().y.toInt())) {
                    endTeaching()
                    return@captureGesture notice("Start the gesture inside the highlighted control.")
                }
                val relative = points.map {
                    MacroPoint((it.x - bounds.left) / bounds.width(), (it.y - bounds.top) / bounds.height())
                }
                val stroke = MacroStroke(relative, duration.coerceIn(1L, 3_000L))
                val step = buildStep(latest, currentCapture, fresh, MacroAction.GESTURE, stroke)
                if (step == null) {
                    endTeaching()
                    return@captureGesture notice("Choose a uniquely identifiable gesture anchor.")
                }
                if (!playback.gesture(stroke, bounds) { accepted ->
                    handler.postDelayed({
                        if (generation == teachGeneration) {
                            endTeaching()
                            if (accepted) appendStep(currentCapture, step) else notice("The gesture was interrupted.")
                        }
                    }, 400L)
                }) {
                    endTeaching()
                    notice("Move the Macros pad out of the gesture path and try again.")
                }
            }
        }
    }

    private fun endTeaching() {
        teaching = false
        overlay.removeCapture()
        overlay.highlight()
        render()
    }

    private fun point(
        title: String,
        screen: MacroScreen,
        recording: MacroRecording? = null,
        nodePicker: Boolean = false,
        confirm: (Hit) -> Unit,
    ) {
        aim = Aim(title, MacroBinding(screen, screen.scope.browser && screen.scope.origin == null),
            recording, nodePicker, confirm)
        render()
        overlay.showPointer("Run or select the highlighted target", ::confirmAim, ::refreshTargets)
        refreshTargets()
    }

    private fun findHit(picking: Aim, frame: MacroScreen): Hit? {
        if (!frame.complete || !picking.binding.matches(frame)) return null
        val (x, y) = overlay.pointerPoint() ?: return null
        if (overlay.dockBounds()?.contains(x, y) == true || snippetOverlay.dockBounds()?.contains(x, y) == true) return null
        if (picking.nodePicker) {
            val hit = frame.at(x, y)?.parentsAndSelf()?.firstOrNull { it.selector.identifiable } ?: return null
            return Hit(hit, null)
        }
        val row = frame.anchorAt(x, y, picking.recording?.itemShape, picking.recording?.itemDepth) ?: return null
        if (frame.rows(row.identity.shape, depth = row.depth).count { row.identity.matches(it.identity) } != 1) return null
        return Hit(row.node, row)
    }

    private fun confirmAim() {
        val picking = aim ?: return
        if (playback.active || runningBatch) return
        val frame = screen() ?: return notice("The app is unavailable.")
        if (!picking.binding.matches(frame)) return refreshTargets()
        val hit = findHit(picking, frame)
        val previous = picking.preview
        if (hit == null || previous == null || !previous.sameTarget(hit)) {
            updateAim(picking, hit)
            return notice("Check the highlighted target and tap again.")
        }
        picking.confirm(hit)
    }

    private fun updateAim(picking: Aim, hit: Hit?) {
        val changed = picking.preview?.title != hit?.title
        picking.preview = hit
        overlay.highlight(hit?.node?.bounds, overlay.pointerPoint())
        if (changed) render()
    }

    private fun leaveAim() {
        aim = null
        overlay.removePointer()
        overlay.highlight()
    }

    private fun refreshTargets() {
        val frame = screen() ?: return
        val editing = capture
        val picking = aim
        val selecting = marking
        if ((editing != null && !editing.binding.matches(frame)) ||
            (picking != null && !picking.binding.matches(frame)) ||
            (selecting != null && !selecting.choice.binding.matches(frame))) {
            cancelOperations(keepRecording = true)
            status = "The app or site changed."
            render()
            return
        }
        if (playback.active) playback.onScreenChanged(frame)
        else if (picking != null) updateAim(picking, findHit(picking, frame))
        else if (selecting != null) showMarks(selecting, frame)
        editing?.remember(frame)
    }

    private fun options() {
        overlay.choose("Macro options", listOf("Step through", "Mark items", "Edit steps", "Manage recordings")) { index ->
            when (index) {
                0 -> chooseForRun(PlayMode.STEPS)
                1 -> chooseForRun(PlayMode.MARK)
                2 -> chooseForRun(PlayMode.EDIT)
                else -> manageRecordings()
            }
        }
    }

    private fun chooseForRun(mode: PlayMode) {
        val frame = screen() ?: return notice("Open the app where you want to use the macro.")
        val currentDraft = draft
        val preset = saved.firstOrNull { it.id == selected }
        val automatic = currentDraft?.takeIf { it.scope.matchesAutomatically(frame.scope) }
            ?: if (currentDraft == null) preset?.automatic(frame.scope) else null
        if (automatic != null) {
            useChoice(Choice(automatic, MacroBinding(frame, false), if (currentDraft == null) preset?.id else editPresetId), mode)
            return
        }
        val variants = (currentDraft?.let(::listOf) ?: preset?.recordings.orEmpty()).filter { it.scope.canChoose(frame.scope) }
        if (variants.isEmpty()) return notice("This macro has no recording for the current app or site.")
        overlay.choose("Choose a website recording for this run", variants.map { scopeLabel(it.scope) }) { index ->
            val latest = screen() ?: return@choose
            val recording = variants[index]
            if (!recording.scope.canChoose(latest.scope) || !frame.sameSurface(latest)) {
                return@choose notice("The app or site changed.")
            }
            useChoice(Choice(recording, MacroBinding(latest, true),
                if (currentDraft == null) preset?.id else editPresetId, manual = true), mode)
        }
    }

    private fun useChoice(choice: Choice, mode: PlayMode) {
        val frame = screen() ?: return notice("The app is unavailable.")
        if (!choice.binding.matches(frame)) return notice("The app or site changed.")
        when {
            mode == PlayMode.EDIT -> overlay.choose("Choose a step to replace", choice.recording.steps.map { it.summary }) {
                replace(choice, it, null)
            }
            mode == PlayMode.MARK -> startMarking(choice, frame)
            choice.recording.itemShape == null -> play(choice, null, mode)
            else -> point("Aim at an item", frame, choice.recording) { hit -> play(choice, hit.row?.identity, mode) }
        }
    }

    private fun play(choice: Choice, item: MacroItem?, mode: PlayMode) {
        runChoice = choice
        runItem = item
        overlay.setPointerEnabled(false)
        overlay.highlight()
        status = null
        playback.start(choice.recording, choice.binding, item, mode == PlayMode.STEPS, choice.manual) { error ->
            preview = null
            runChoice = null
            runItem = null
            status = error ?: "Macro complete."
            overlay.highlight()
            overlay.setPointerEnabled(true)
            refreshTargets()
            render()
            if (error != null) notice(error)
        }
        render()
    }

    private fun showPlayback(value: MacroPlayback.Preview) {
        preview = value
        overlay.highlight(value.bounds)
        render()
    }

    private fun replace(choice: Choice, index: Int, currentItem: MacroItem?) {
        leaveAim()
        val frame = screen() ?: return notice("The app is unavailable.")
        if (!choice.binding.matches(frame)) return notice("The app or site changed.")
        fun start(item: MacroItem?) {
            val recording = choice.recording
            capture = Capture(recording.scope, choice.binding, item, recording.list,
                recording.itemDepth, Replacement(choice, index))
            runChoice = null
            runItem = null
            render()
        }
        if (choice.recording.steps[index].insideItem && currentItem == null) {
            point("Choose an item for this step", frame, choice.recording) { hit ->
                leaveAim()
                start(hit.row?.identity)
            }
        } else start(currentItem)
    }

    private fun startMarking(choice: Choice, frame: MacroScreen) {
        val list = choice.recording.list?.let { frame.lists(it).singleOrNull() }
        if (list == null || choice.recording.itemShape == null ||
            choice.recording.steps.firstOrNull()?.insideItem != true) {
            return notice("Open the recorded list and choose a macro that starts inside an item.")
        }
        status = null
        val selecting = Marking(choice)
        marking = selecting
        render()
        showMarks(selecting, frame)
    }

    private fun showMarks(selecting: Marking, frame: MacroScreen) {
        val recording = selecting.choice.recording
        val list = recording.list?.let { frame.lists(it).singleOrNull() }
        if (!frame.complete || list == null || recording.itemShape == null) {
            overlay.clearMarkers()
            selecting.markers = emptyList()
            selecting.markerWindow = -1
            return
        }
        val rows = frame.rows(recording.itemShape, list, recording.itemDepth)
        val docks = listOfNotNull(overlay.dockBounds(), snippetOverlay.dockBounds())
        val positions = rows.mapNotNull { row ->
            val identity = row.identity
            val bounds = Rect(row.node.bounds)
            if (!bounds.intersect(list.bounds) || docks.any { Rect.intersects(it, bounds) } ||
                rows.count { identity.matches(it.identity) } != 1) return@mapNotNull null
            val checked = selecting.items.any(identity::matches)
            MacroOverlay.Mark(bounds, checked, "${if (checked) "Unmark" else "Mark"} ${identity.title}") { x, y ->
                val latest = screen() ?: return@Mark
                if (!selecting.choice.binding.matches(latest)) return@Mark
                val hit = latest.anchorAt(x, y, recording.itemShape, recording.itemDepth)
                if (hit == null || !identity.matches(hit.identity) || hit.node.info != row.node.info ||
                    latest.rows(identity.shape, depth = recording.itemDepth).count { identity.matches(it.identity) } != 1) {
                    refreshTargets()
                    return@Mark notice("The row changed. Mark it again.")
                }
                if (checked) selecting.items.removeAll(identity::matches)
                else selecting.items.add(identity)
                render()
                showMarks(selecting, latest)
            }
        }
        val signature = positions.map { Triple(it.bounds, it.checked, it.description) }
        if (signature != selecting.markers || selecting.markerWindow != frame.windowId) {
            selecting.markers = signature
            selecting.markerWindow = frame.windowId
            overlay.markRows(positions)
        }
    }

    private fun reviewBatch() {
        val selecting = marking ?: return
        val items = selecting.items.toList()
        if (items.isEmpty()) return
        val choices = listOf("Run ${items.size} marked") + items.map { "Remove · ${it.title}" }
        overlay.choose("Review marked items", choices) { index ->
            if (marking !== selecting) return@choose
            if (index == 0) {
                marking = null
                overlay.clearMarkers()
                runningBatch = true
                status = "Finding the first marked item…"
                batch.start(selecting.choice.recording, selecting.choice.binding, items, selecting.choice.manual)
                render()
            } else {
                selecting.items.removeAt(index - 1)
                render()
                refreshTargets()
                if (selecting.items.isNotEmpty()) reviewBatch()
            }
        }
    }

    private fun batchFinished(message: String) {
        runningBatch = false
        preview = null
        status = message
        overlay.highlight()
        render()
    }

    private fun choosePreset() {
        val presets = saved
        overlay.choose("Saved presets", presets.map { it.name }) { index ->
            if (draft != null) {
                overlay.choose("Switch presets?", listOf("Discard unsaved recording and switch")) {
                    select(presets[index].id)
                }
            } else select(presets[index].id)
        }
    }

    private fun focusedEditor(frame: MacroScreen): AccessibilityNodeInfo? =
        frame.nodes.singleOrNull {
            it.info.isFocused && it.info.isEditable && it.info.isEnabled && !it.info.isPassword
        }?.info

    private fun editorText(node: AccessibilityNodeInfo): String =
        if (node.isShowingHintText) "" else node.text?.toString().orEmpty()

    private fun insertSnippet(snippet: MacroSnippet) {
        if (!snippetsActive) return
        if (playback.active || runningBatch) return notice("Stop playback before inserting a snippet.")
        val frame = screen(includePopup = false) ?: return notice("Focus the prompt or text field first.")
        val node = focusedEditor(frame) ?: return notice("Focus the prompt or text field first.")
        val original = editorText(node)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val input = inputMethod
            val editor = input?.currentInputEditorInfo
            val connection = input?.currentInputConnection
            if (editor?.packageName == frame.scope.app && connection != null) {
                if (passwordEditor(editor)) return notice("Snippets are unavailable in password fields.")
                if (inputComposing) return notice("Finish the current word before inserting a snippet.")
                val selStart = if (inputSelStart >= 0) inputSelStart else node.textSelectionStart
                val selEnd = if (inputSelEnd >= 0) inputSelEnd else node.textSelectionEnd
                val imeInsertion = insertMacroSnippet(original, selStart, selEnd, snippet.text)
                connection.commitText(snippet.text, 1, null)
                verifySnippetInsertion(frame, node, imeInsertion, appended = false)
                return
            }
        }
        val insertion = insertMacroSnippet(original, node.textSelectionStart, node.textSelectionEnd, snippet.text)
        if (node.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }) {
            return notice("This field does not accept text insertion.")
        }
        val text = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, insertion.text)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, text)) {
            return notice("The app did not accept the snippet.")
        }
        if (node.refresh() && node.isFocused && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_SELECTION }) {
            val selection = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, insertion.caret)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, insertion.caret)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection)
        }
        verifySnippetInsertion(frame, node, insertion, insertion.appended)
    }

    private fun verifySnippetInsertion(
        original: MacroScreen,
        node: AccessibilityNodeInfo,
        insertion: MacroInsertion,
        appended: Boolean,
    ) {
        handler.postDelayed({
            if (!snippetsActive) return@postDelayed
            val current = screen(includePopup = false)
            val editor = current?.takeIf { it.scope.app == original.scope.app && it.windowId == node.windowId }
                ?.let(::focusedEditor)
            if (editor != null && editorText(editor) == insertion.text) {
                notice(if (appended) "Snippet added at the end." else "Snippet inserted.")
            } else {
                notice("Check the field. Float Tools could not confirm insertion.")
            }
        }, 320L)
    }

    private fun passwordEditor(editor: EditorInfo): Boolean {
        val variation = editor.inputType and InputType.TYPE_MASK_VARIATION
        return when (editor.inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation in setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    @TargetApi(Build.VERSION_CODES.TIRAMISU)
    override fun onCreateInputMethod(): InputMethod = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            inputComposing = false
            inputSelStart = attribute.initialSelStart
            inputSelEnd = attribute.initialSelEnd
        }

        override fun onUpdateSelection(
            oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
            candidatesStart: Int, candidatesEnd: Int,
        ) {
            inputComposing = candidatesStart >= 0 && candidatesEnd > candidatesStart
            inputSelStart = newSelStart
            inputSelEnd = newSelEnd
        }

        override fun onFinishInput() {
            inputComposing = false
            inputSelStart = -1
            inputSelEnd = -1
        }
    }

    private fun manageSnippets() {
        startActivity(Intent(this, SnippetsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
    }

    private fun reloadSnippets() {
        snippets = try {
            store.loadSnippets()
        } catch (_: Exception) {
            null
        }
    }

    private fun select(id: String) {
        selected = id
        getSharedPreferences("macro_overlay", MODE_PRIVATE).edit().putString("selected", id).apply()
        draft = null
        editPresetId = null
        addToPresetId = null
        status = null
        render()
    }

    private fun saveDraft() {
        val recording = draft ?: return
        val edited = saved.firstOrNull { it.id == editPresetId }
        if (edited != null) {
            savePreset(edited.withRecording(recording))
            return
        }
        val destination = saved.firstOrNull { it.id == addToPresetId }
        if (destination != null) {
            addRecording(destination, recording)
            return
        }
        val presets = saved
        if (presets.isEmpty()) overlay.name { savePreset(MacroPreset(name = it, recordings = listOf(recording))) }
        else overlay.choose("Save recording", listOf("New preset") + presets.map { "Add to ${it.name}" }) { index ->
            if (index == 0) overlay.name { savePreset(MacroPreset(name = it, recordings = listOf(recording))) }
            else addRecording(presets[index - 1], recording)
        }
    }

    private fun addRecording(preset: MacroPreset, recording: MacroRecording) {
        val updated = preset.withRecording(recording)
        if (preset.recordings.any { it.scope == recording.scope }) {
            overlay.choose("Replace the recording for ${scopeLabel(recording.scope)}?", listOf("Replace recording")) {
                savePreset(updated)
            }
        } else savePreset(updated)
    }

    private fun savePreset(preset: MacroPreset) {
        if (!storeAvailable) return notice("Saved macros could not be read.")
        val updated = saved.filterNot { it.id == preset.id }.plus(preset).sortedBy { it.name.lowercase() }
        try {
            store.save(updated)
        } catch (_: Exception) {
            return notice("Could not save the macro.")
        }
        saved = updated
        select(preset.id)
        status = "Saved ${preset.name}."
        render()
    }

    private fun manageRecordings() {
        val preset = saved.firstOrNull { it.id == selected }
        if (preset == null) return notice("Save a preset to manage its app recordings.")
        overlay.choose(preset.name, listOf("Add recording for this app") + preset.recordings.map { scopeLabel(it.scope) }) { index ->
            if (index == 0) chooseRecordingMode(preset.id)
            else overlay.review(scopeLabel(preset.recordings[index - 1].scope),
                preset.recordings[index - 1].steps.map { it.summary }, "Done") { }
        }
    }

    private fun scopeLabel(scope: MacroScope): String {
        if (scope.origin != null) return scope.origin
        val name = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(scope.app, 0)).toString()
        }.getOrDefault(scope.app)
        return if (scope.browser) "$name · site not identified" else name
    }

    private fun notice(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private class Capture(
        val scope: MacroScope,
        val binding: MacroBinding,
        val item: MacroItem?,
        val list: MacroSelector?,
        val itemDepth: Int?,
        val replacement: Replacement? = null,
        val destination: String? = null,
    ) {
        val steps = mutableListOf<MacroStep>()
        val scrollPositions = mutableMapOf<MacroSelector, Pair<Int, Int>>()
        var lastScroll = 0L
        val recent = ArrayDeque<ObservedScreen>()

        fun remember(frame: MacroScreen) {
            val now = SystemClock.uptimeMillis()
            while (recent.size >= 4 || recent.lastOrNull()?.seenAt?.let { now - it > 2_000L } == true) {
                recent.removeLast()
            }
            if (recent.firstOrNull()?.frame !== frame) recent.addFirst(ObservedScreen(frame, now))
        }
    }

    private data class ObservedScreen(val frame: MacroScreen, val seenAt: Long)

    private class Aim(
        val title: String,
        val binding: MacroBinding,
        val recording: MacroRecording?,
        val nodePicker: Boolean,
        val confirm: (Hit) -> Unit,
    ) {
        var preview: Hit? = null
    }

    private data class Hit(val node: MacroNode, val row: MacroRow?) {
        val title get() = row?.identity?.title ?: node.selector.name
        fun sameTarget(other: Hit): Boolean =
            node.info == other.node.info && node.bounds == other.node.bounds &&
                node.selector == other.node.selector && row?.identity == other.row?.identity
    }

    private class Marking(val choice: Choice) {
        val items = mutableListOf<MacroItem>()
        var markers = emptyList<Triple<Rect, Boolean, String>>()
        var markerWindow = -1
    }

    private data class Choice(val recording: MacroRecording, val binding: MacroBinding, val presetId: String?, val manual: Boolean = false)
    private data class Replacement(val choice: Choice, val index: Int)
    private enum class PlayMode { ONCE, STEPS, MARK, EDIT }

    companion object {
        private val recordableEvents = setOf(AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED, AccessibilityEvent.TYPE_VIEW_SCROLLED)

        fun accessibilityEnabled(context: Context): Boolean {
            val component = ComponentName(context, MacroAccessibilityService::class.java)
            return context.getSystemService(AccessibilityManager::class.java)
                .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { ComponentName.unflattenFromString(it.id) == component }
        }
    }
}
