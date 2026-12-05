package com.floatplay.overlay

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo

internal class MacroNode(val info: AccessibilityNodeInfo, val parent: MacroNode?, val depth: Int) {
    val children = mutableListOf<MacroNode>()
    val id = info.viewIdResourceName.orEmpty()
    val role = info.className?.toString().orEmpty()
    val label = if (info.isEditable || info.isPassword) "" else
        sequenceOf(info.contentDescription, info.text).mapNotNull { it?.toString()?.trim() }
            .firstOrNull { it.isNotEmpty() && it.length <= 160 }.orEmpty()
    val bounds = Rect().also(info::getBoundsInScreen)
    val selector = MacroSelector(id, role, label, ancestors().firstNotNullOfOrNull { it.id.ifEmpty { null } }.orEmpty())
    val shape get() = MacroSelector(id, role, parentId = selector.parentId)

    fun ancestors(): Sequence<MacroNode> = generateSequence(parent) { it.parent }
    fun parentsAndSelf(): Sequence<MacroNode> = generateSequence(this) { it.parent }
    fun inScope(node: MacroNode): Boolean = parentsAndSelf().any { it === node }

    fun actionFor(action: MacroAction): Int? {
        if (!info.isEnabled || bounds.isEmpty) return null
        val candidates = when (action) {
            MacroAction.TAP -> intArrayOf(AccessibilityNodeInfo.ACTION_CLICK)
            MacroAction.HOLD -> intArrayOf(AccessibilityNodeInfo.ACTION_LONG_CLICK)
            MacroAction.UP -> intArrayOf(AccessibilityAction.ACTION_SCROLL_UP.id, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            MacroAction.DOWN -> intArrayOf(AccessibilityAction.ACTION_SCROLL_DOWN.id, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            MacroAction.LEFT -> intArrayOf(AccessibilityAction.ACTION_SCROLL_LEFT.id)
            MacroAction.RIGHT -> intArrayOf(AccessibilityAction.ACTION_SCROLL_RIGHT.id)
            MacroAction.GESTURE -> return null
        }
        return candidates.firstOrNull { candidate -> info.actionList.any { it.id == candidate } }
    }

    fun listContainer(): MacroNode? = ancestors().firstOrNull { it.isList() }

    fun isList(): Boolean =
        info.isScrollable || info.collectionInfo != null || role.endsWith("ListView") || role.endsWith("RecyclerView")

    fun pane(): MacroSelector? = ancestors().firstNotNullOfOrNull { node ->
        val title = node.info.paneTitle?.toString()?.take(160).orEmpty()
        if (title.isNotEmpty() && title == node.label) node.selector
        else if (node.id.isNotEmpty()) node.shape
        else null
    }
}

internal data class MacroRow(val node: MacroNode, val identity: MacroItem, val list: MacroNode?) {
    val depth get() = node.depth - (list?.depth ?: 0)
}

internal class MacroScreen(window: AccessibilityWindowInfo, root: AccessibilityNodeInfo, originHint: String? = null) {
    val windowId = window.id
    private val windowTitle = window.title?.toString().orEmpty()
    val nodes = mutableListOf<MacroNode>()
    val scope: MacroScope
    val complete: Boolean

    init {
        val app = root.packageName?.toString().orEmpty()
        val queue = ArrayDeque<MacroNode>()
        queue.add(MacroNode(root, null, 0))
        var visited = 0
        var truncated = false
        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val node = queue.removeFirst()
            visited++
            nodes.add(node)
            if (node.info.isEditable) continue
            if (node.info.childCount > MAX_NODES) truncated = true
            for (index in 0 until minOf(node.info.childCount, MAX_NODES)) {
                if (visited + queue.size >= MAX_NODES) {
                    truncated = true
                    break
                }
                val child = node.info.getChild(index) ?: continue
                if (!child.isVisibleToUser || child.isPassword || child.packageName?.toString() != app) continue
                val next = MacroNode(child, node, node.depth + 1)
                node.children.add(next)
                queue.add(next)
            }
        }
        complete = !truncated
        val browser = app in browsers
        val origin = if (browser) nodes.firstNotNullOfOrNull {
            if (it.id in addressBarIds) it.info.text?.toString()?.let(::macroWebOrigin) else null
        } ?: originHint else null
        scope = MacroScope(app, origin, browser)
    }

    fun sameSurface(other: MacroScreen): Boolean = windowId == other.windowId && windowTitle == other.windowTitle

    fun nodeFor(source: AccessibilityNodeInfo): MacroNode? = nodes.firstOrNull { it.info == source }

    fun at(x: Int, y: Int): MacroNode? = nodes.asSequence().filter { it.bounds.contains(x, y) && !it.info.isEditable }
        .maxWithOrNull(compareBy<MacroNode> { it.depth }.thenBy { -it.bounds.width().toLong() * it.bounds.height() })

    fun anchorAt(x: Int, y: Int, shape: MacroSelector? = null, depth: Int? = null): MacroRow? {
        val hit = at(x, y) ?: return null
        if (shape != null) return hit.parentsAndSelf().firstNotNullOfOrNull {
            if (sameShape(shape, it.shape)) row(it)?.takeIf { depth == null || it.depth == depth } else null
        }
        val line = hit.parentsAndSelf().takeWhile { !it.isList() && it.parent != null }.toList()
        val item = line.firstOrNull { it.info.collectionItemInfo != null }
            ?: line.firstOrNull { it.parent?.isList() == true && (it.children.size > 1 || it.label.isNotEmpty()) }
            ?: line.firstOrNull { candidate ->
                candidate.parent?.children?.count {
                    sameShape(candidate.shape, it.shape) && it.children.isNotEmpty()
                }?.let { it > 1 } == true
            }
            ?: line.firstOrNull { it.label.isNotEmpty() && it.actionFor(MacroAction.TAP) != null }
        return item?.let(::row)
    }

    fun rows(shape: MacroSelector, list: MacroNode? = null, depth: Int? = null): List<MacroRow> = nodes
        .filter { !it.isList() && sameShape(shape, it.shape) && (list == null || it.inScope(list)) }
        .mapNotNull(::row)
        .filter { (depth == null || it.depth == depth) && (list == null || it.list === list) }

    fun lists(selector: MacroSelector): List<MacroNode> =
        nodes.filter { it.isList() && sameShape(selector, it.shape) }

    fun resolve(step: MacroStep, item: MacroRow?): List<MacroNode> {
        if (!complete || (step.insideItem && item == null)) return emptyList()
        return nodes.asSequence()
            .filter { !it.info.isEditable && if (step.useItem) it === item?.node else step.target.matches(it.selector) }
            .filter { !step.insideItem || it.inScope(checkNotNull(item).node) }
            .filter { node -> step.pane == null || node.ancestors().any { step.pane.matches(it.selector) } }
            .mapNotNull { node ->
                if (step.action == MacroAction.GESTURE) node.takeIf { it.info.isEnabled && !it.bounds.isEmpty }
                else node.parentsAndSelf().take(4).takeWhile { !step.insideItem || it.inScope(checkNotNull(item).node) }
                    .firstOrNull { it.actionFor(step.action) != null }
            }
            .distinct()
            .toList()
    }

    private fun row(node: MacroNode): MacroRow? {
        val list = node.listContainer()
        if (node.bounds.isEmpty || (list != null && !Rect.intersects(node.bounds, list.bounds))) return null
        val details = nodes.asSequence().filter { it.inScope(node) && !it.info.isEditable }
            .map { it.label }.filter { it.isNotEmpty() }.distinct().take(12).toList()
        val title = details.firstOrNull() ?: return null
        return MacroRow(node, MacroItem(node.shape, title, details), list)
    }

    companion object {
        private const val MAX_NODES = 900
        private val browsers = setOf(
            "com.android.chrome", "com.chrome.beta", "com.chrome.dev", "com.chrome.canary",
            "org.mozilla.firefox", "org.mozilla.firefox_beta", "org.mozilla.fenix",
            "com.microsoft.emmx", "com.brave.browser", "com.sec.android.app.sbrowser",
        )
        private val addressBarIds = browsers.flatMap { app ->
            listOf("url_bar", "mozac_browser_toolbar_url_view", "mozac_browser_toolbar_edit_url_view",
                "location_bar_edit_text").map { "$app:id/$it" }
        }.toSet()

        private fun sameShape(expected: MacroSelector, actual: MacroSelector): Boolean =
            expected.role == actual.role && expected.id == actual.id && expected.parentId == actual.parentId
    }
}
