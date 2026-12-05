package com.floatplay.overlay

import android.os.Handler
import android.os.SystemClock

internal class MacroBatch(
    private val handler: Handler,
    private val screen: () -> MacroScreen?,
    private val playback: MacroPlayback,
    private val progress: (String) -> Unit,
    private val done: (String) -> Unit,
) {
    private var running: Run? = null

    fun start(recording: MacroRecording, binding: MacroBinding, selection: List<MacroItem>, previewFirst: Boolean) {
        if (selection.isEmpty()) return
        running = Run(recording, binding, selection, previewFirst)
        handler.postDelayed(scan, SETTLE_MS)
    }

    fun stop() {
        running = null
        handler.removeCallbacks(scan)
        handler.removeCallbacks(find)
        handler.removeCallbacks(verify)
    }

    private val find = Runnable { findItem() }
    private val verify = Runnable { verifyItem() }
    private val scan = Runnable { scanList() }

    private fun scanList() {
        val run = running ?: return
        val current = snapshot(run) ?: return
        val viewport = current.rows.sortedWith(compareBy({ it.node.bounds.top }, { it.node.bounds.left }))
            .map { VisibleRow(it.identity, it.node.info.collectionItemInfo?.rowIndex?.takeIf { index -> index >= 0 }) }
        if (run.scanPrevious == viewport) {
            if (SystemClock.uptimeMillis() < run.deadline) handler.postDelayed(scan, SETTLE_MS)
            else finish(run, "The list did not expose enough information to verify scrolling.")
            return
        }
        if (run.direction == MacroAction.DOWN) {
            val previous = run.scanPrevious.orEmpty()
            val overlap = (minOf(previous.size, viewport.size) downTo 1).firstOrNull { count ->
                val suffix = previous.takeLast(count)
                suffix == viewport.take(count) && (suffix.all { it.index != null } ||
                    suffix.map { it.item }.distinct().size >= 2)
            } ?: 0
            for (row in viewport.drop(overlap)) {
                if (row.index != null && !run.scannedIndices.add(row.index to row.item)) continue
                val key = run.items.firstOrNull { it.matches(row.item) } ?: continue
                val seen = run.matches.getOrDefault(key, 0) + 1
                run.matches[key] = seen
                if (seen > 1) {
                    finish(run, "More than one row matches ${key.title}.")
                    return
                }
            }
        }
        if (run.moves >= MAX_MOVES) {
            finish(run, "Could not verify every selected item within the scroll limit.")
            return
        }
        val moved = current.list.actionFor(run.direction)?.let(current.list.info::performAction) == true
        if (moved) {
            run.moves++
            run.scanPrevious = viewport
            run.deadline = SystemClock.uptimeMillis() + VERIFY_MS
            progress("Checking the list for duplicate matches…")
            handler.postDelayed(scan, SETTLE_MS)
        } else if (run.direction == MacroAction.UP) {
            run.direction = MacroAction.DOWN
            run.scanPrevious = null
            handler.post(scan)
        } else {
            val missing = run.items.firstOrNull { run.matches[it] != 1 }
            if (missing != null) finish(run, "Could not verify ${missing.title} in the list.")
            else {
                run.moves = 0
                run.direction = MacroAction.UP
                handler.post(find)
            }
        }
    }

    private fun findItem() {
        val run = running ?: return
        val current = snapshot(run) ?: return
        val matches = current.rows.filter { run.item.matches(it.identity) }
        if (matches.size > 1) {
            finish(run, "More than one row matches ${run.item.title}.")
            return
        }
        if (matches.size == 1) {
            progress("${run.index + 1} of ${run.items.size} · ${run.item.title}")
            run.before = current.rows.map { it.identity }
            playback.start(run.recording, run.binding, run.item, stepThrough = false,
                previewFirst = run.previewFirst && run.index == 0) { error ->
                if (running === run) {
                    if (error != null) finish(run, error)
                    else {
                        run.deadline = SystemClock.uptimeMillis() + VERIFY_MS
                        handler.postDelayed(verify, SETTLE_MS)
                    }
                }
            }
            return
        }
        if (run.moves >= MAX_MOVES) {
            finish(run, "Could not find ${run.item.title} within the scroll limit.")
            return
        }
        val visible = current.rows.map { it.identity }
        val accepted = if (run.lastViewport == visible) false else {
            current.list.actionFor(run.direction)?.let(current.list.info::performAction) == true
        }
        if (accepted) {
            run.moves++
            run.lastViewport = visible
            progress("Finding ${run.item.title}…")
        } else if (run.direction == MacroAction.UP) {
            run.direction = MacroAction.DOWN
            run.lastViewport = null
        } else {
            finish(run, "Could not find ${run.item.title}.")
            return
        }
        handler.postDelayed(find, SETTLE_MS)
    }

    private fun verifyItem() {
        val run = running ?: return
        val current = snapshot(run, verifying = true)
        if (current != null && running === run) {
            val after = current.rows.map { it.identity }
            if (macroRemovalObserved(run.item, run.before, after)) {
                run.index++
                if (run.index == run.items.size) {
                    finish(run, "Batch complete.")
                } else {
                    run.direction = MacroAction.UP
                    run.lastViewport = null
                    run.moves = 0
                    handler.post(find)
                }
                return
            }
        }
        if (running !== run) return
        if (SystemClock.uptimeMillis() < run.deadline) handler.postDelayed(verify, SETTLE_MS)
        else finish(run, "Could not verify that ${run.item.title} left the list. Review it before trying again.")
    }

    private fun snapshot(run: Run, verifying: Boolean = false): Snapshot? {
        val frame = screen()
        if (frame != null && !run.binding.matches(frame)) {
            finish(run, "The app or site changed.")
            return null
        }
        val list = if (frame?.complete == true) run.recording.list?.let { frame.lists(it).singleOrNull() } else null
        if (frame == null || list == null) {
            if (!verifying) finish(run, "The recorded list is unavailable or ambiguous.")
            return null
        }
        val shape = checkNotNull(run.recording.itemShape)
        return Snapshot(list, frame.rows(shape, list, run.recording.itemDepth))
    }

    private fun finish(run: Run, message: String) {
        stop()
        done("${run.index} of ${run.items.size} verified. $message")
    }

    private data class Snapshot(val list: MacroNode, val rows: List<MacroRow>)
    private data class VisibleRow(val item: MacroItem, val index: Int?)
    private class Run(
        val recording: MacroRecording,
        val binding: MacroBinding,
        val items: List<MacroItem>,
        val previewFirst: Boolean,
    ) {
        var index = 0
        var moves = 0
        var direction = MacroAction.UP
        var lastViewport: List<MacroItem>? = null
        var scanPrevious: List<VisibleRow>? = null
        val scannedIndices = mutableSetOf<Pair<Int, MacroItem>>()
        val matches = mutableMapOf<MacroItem, Int>()
        var before: List<MacroItem> = emptyList()
        var deadline = 0L
        val item get() = items[index]
    }

    companion object {
        private const val SETTLE_MS = 360L
        private const val VERIFY_MS = 3_000L
        private const val MAX_MOVES = 50
    }
}

internal fun macroRemovalObserved(target: MacroItem, before: List<MacroItem>, after: List<MacroItem>): Boolean {
    if (before.count(target::matches) != 1 || after.any(target::matches)) return false
    val neighbors = before.filterNot(target::matches)
    if (after.any { row -> row.title == target.title && neighbors.none { it.matches(row) } }) return false
    return if (neighbors.isEmpty()) after.isEmpty() else after.any { row -> neighbors.any { it.matches(row) } }
}
