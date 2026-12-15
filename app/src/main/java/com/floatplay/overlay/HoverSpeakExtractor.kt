package com.floatplay.overlay

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/** Which scope of UI content Hover Speak should extract when double-tapped. */
enum class SpeakMode(val prefValue: String) {
    SINGLE_ITEM("single"),
    SAME_SENDER("same_sender"),
    TO_END("to_end");

    companion object {
        fun fromPref(raw: String?): SpeakMode =
            entries.firstOrNull { it.prefValue == raw } ?: SINGLE_ITEM
    }
}

/** How Hover Speak hands content to Select to Speak. */
enum class SpeakEngine(val prefValue: String) {
    POPUP("popup"),
    ON_SCREEN("on_screen");

    companion object {
        fun fromPref(raw: String?): SpeakEngine =
            entries.firstOrNull { it.prefValue == raw } ?: POPUP
    }
}

/** Pure-Kotlin screen bounds so extraction logic runs cleanly in JVM unit tests. */
data class SpeakBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val area: Long get() = width.toLong() * height.toLong()
    val isEmpty: Boolean get() = right <= left || bottom <= top
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    fun contains(x: Int, y: Int): Boolean = !isEmpty && x in left until right && y in top until bottom

    fun intersects(other: SpeakBounds): Boolean =
        !isEmpty && !other.isEmpty && left < other.right && right > other.left && top < other.bottom && bottom > other.top

    fun union(other: SpeakBounds): SpeakBounds = when {
        isEmpty -> other
        other.isEmpty -> this
        else -> SpeakBounds(
            minOf(left, other.left),
            minOf(top, other.top),
            maxOf(right, other.right),
            maxOf(bottom, other.bottom),
        )
    }

    fun toRect(): Rect = Rect(left, top, right, bottom)

    companion object {
        val EMPTY = SpeakBounds(0, 0, 0, 0)
        fun fromRect(rect: Rect): SpeakBounds = SpeakBounds(rect.left, rect.top, rect.right, rect.bottom)
    }
}

/** Immutable snapshot of a visible AccessibilityNodeInfo node. */
data class SpeakNode(
    val index: Int,
    val parentIndex: Int,
    val depth: Int,
    val packageName: String = "",
    val viewId: String = "",
    val className: String = "",
    val text: String = "",
    val contentDescription: String = "",
    val bounds: SpeakBounds = SpeakBounds.EMPTY,
    val isScrollable: Boolean = false,
    val isClickable: Boolean = false,
    val isEditable: Boolean = false,
    val isPassword: Boolean = false,
    val isCollection: Boolean = false,
    val isCollectionItem: Boolean = false,
    val children: List<Int> = emptyList(),
) {
    val isListLike: Boolean
        get() = isScrollable || isCollection ||
            className.endsWith("RecyclerView") ||
            className.endsWith("ListView") ||
            className.endsWith("ScrollView") ||
            className.endsWith("NestedScrollView")
}

enum class BubbleSide { LEFT, RIGHT, FULL_WIDTH, CENTER }

data class SenderSignature(
    val author: String? = null,
    val side: BubbleSide = BubbleSide.FULL_WIDTH,
    val roleHint: String? = null,
) {
    fun matches(other: SenderSignature): Boolean {
        if (author != null && other.author != null) {
            return author.equals(other.author, ignoreCase = true)
        }
        if (roleHint != null && other.roleHint != null) {
            return roleHint == other.roleHint
        }
        if (side == BubbleSide.RIGHT || other.side == BubbleSide.RIGHT) {
            return side == other.side
        }
        // In AI chat apps, assistant turns often mix LEFT headers/bubbles and FULL_WIDTH markdown blocks.
        if ((side == BubbleSide.LEFT || side == BubbleSide.FULL_WIDTH) &&
            (other.side == BubbleSide.LEFT || other.side == BubbleSide.FULL_WIDTH)
        ) {
            return true
        }
        return side == other.side
    }
}

data class ExtractedMessage(
    val rowIndex: Int,
    val bounds: SpeakBounds,
    val text: String,
    val author: String?,
    val sender: SenderSignature,
    val hasExplicitAuthor: Boolean,
) {
    val fingerprint: String
        get() = "${author.orEmpty().lowercase()}|${HoverSpeakExtractor.normalizeKey(text)}"
}

data class HoverPreview(
    val bounds: SpeakBounds,
    val label: String,
    val rowIndex: Int,
    val listIndex: Int?,
)

/** Immutable snapshot of an application window's visible node hierarchy. */
class SpeakTree(
    val nodes: List<SpeakNode>,
    val packageName: String = nodes.firstOrNull()?.packageName.orEmpty(),
) {
    val rootBounds: SpeakBounds = nodes.firstOrNull()?.bounds ?: SpeakBounds.EMPTY

    fun parentOf(node: SpeakNode): SpeakNode? =
        if (node.parentIndex in nodes.indices) nodes[node.parentIndex] else null

    fun ancestors(node: SpeakNode): Sequence<SpeakNode> =
        generateSequence(parentOf(node)) { parentOf(it) }

    fun parentsAndSelf(node: SpeakNode): Sequence<SpeakNode> =
        generateSequence(node) { parentOf(it) }

    fun hitTest(x: Int, y: Int): SpeakNode? {
        val containing = nodes.filter { it.bounds.contains(x, y) && !it.isPassword }
        if (containing.isEmpty()) return null
        val nonEditable = containing.filterNot { it.isEditable }
        val pool = nonEditable.ifEmpty { containing }
        // Prefer the deepest text-bearing node at (x, y); fall back to deepest smallest node.
        val withText = pool.filter { it.text.isNotBlank() || it.contentDescription.isNotBlank() }
        val targetPool = withText.ifEmpty { pool }
        return targetPool.maxWithOrNull(compareBy<SpeakNode> { it.depth }.thenBy { -it.bounds.area })
    }

    /** Finds the scrollable conversation/content container enclosing [node], descending single-child wrappers. */
    fun findListContainer(node: SpeakNode): SpeakNode? {
        val scrollable = ancestors(node).firstOrNull { it.isListLike && it.bounds.height > 120 }
            ?: return null
        return unwrapSingleListChild(scrollable)
    }

    /** Returns the list node suitable for scrolling (the actual scrollable ancestor, not its inner wrapper). */
    fun findScrollableAncestor(node: SpeakNode): SpeakNode? =
        ancestors(node).firstOrNull { it.isScrollable && it.bounds.height > 120 }
            ?: ancestors(node).firstOrNull { it.isListLike && it.bounds.height > 120 }

    private fun unwrapSingleListChild(container: SpeakNode): SpeakNode {
        if (container.isCollection ||
            container.className.endsWith("RecyclerView") ||
            container.className.endsWith("ListView")
        ) {
            return container
        }
        var current = container
        repeat(3) {
            val visibleChildren = current.children.map { nodes[it] }.filter { !it.bounds.isEmpty }
            if (visibleChildren.size == 1) {
                val only = visibleChildren[0]
                if (!only.isCollectionItem && only.children.size >= 2) {
                    current = only
                    return@repeat
                }
            }
            return current
        }
        return current
    }

    fun resolveRow(hit: SpeakNode): Pair<SpeakNode, SpeakNode?> {
        val list = findListContainer(hit)
        if (list != null) {
            val directChild = parentsAndSelf(hit).firstOrNull { it.parentIndex == list.index }
            if (directChild != null) return directChild to list
            val collectionItem = parentsAndSelf(hit).firstOrNull { it.isCollectionItem && it.depth > list.depth }
            if (collectionItem != null) return collectionItem to list
        }
        // Outside a list: walk up to a readable block without swallowing the whole screen.
        val screenArea = rootBounds.area.coerceAtLeast(1L)
        val candidate = parentsAndSelf(hit)
            .takeWhile { it.parentIndex >= 0 && it.bounds.area < screenArea * 85 / 100 }
            .firstOrNull { node ->
                val text = HoverSpeakExtractor.extractText(this, node)
                text.isNotBlank() && (node.children.size >= 1 || node.text.isNotBlank() || node.contentDescription.isNotBlank())
            }
        return (candidate ?: hit) to list
    }

    companion object {
        private const val MAX_NODES = 1500

        /** Captures a [SpeakTree] from a live Android [AccessibilityNodeInfo] root. */
        fun capture(root: AccessibilityNodeInfo): SpeakTree {
            val app = root.packageName?.toString().orEmpty()
            val list = mutableListOf<SpeakNode>()
            val childLinks = mutableListOf<MutableList<Int>>()
            val rect = Rect()

            fun visit(info: AccessibilityNodeInfo, parentIndex: Int, depth: Int): Int? {
                if (list.size >= MAX_NODES) return null
                if (info.isPassword) return null
                if (parentIndex >= 0 && !info.isVisibleToUser) return null
                val pkg = info.packageName?.toString().orEmpty()
                if (parentIndex >= 0 && app.isNotEmpty() && pkg.isNotEmpty() && pkg != app) return null

                info.getBoundsInScreen(rect)
                val myIndex = list.size
                val myChildren = mutableListOf<Int>()
                childLinks.add(myChildren)
                list.add(
                    SpeakNode(
                        index = myIndex,
                        parentIndex = parentIndex,
                        depth = depth,
                        packageName = pkg,
                        viewId = info.viewIdResourceName.orEmpty(),
                        className = info.className?.toString().orEmpty(),
                        text = info.text?.toString().orEmpty(),
                        contentDescription = info.contentDescription?.toString().orEmpty(),
                        bounds = SpeakBounds.fromRect(rect),
                        isScrollable = info.isScrollable,
                        isClickable = info.isClickable,
                        isEditable = info.isEditable,
                        isPassword = info.isPassword,
                        isCollection = info.collectionInfo != null,
                        isCollectionItem = info.collectionItemInfo != null,
                    )
                )
                val count = minOf(info.childCount, MAX_NODES - list.size)
                for (i in 0 until count) {
                    if (list.size >= MAX_NODES) break
                    val child = info.getChild(i) ?: continue
                    val childIdx = visit(child, myIndex, depth + 1)
                    if (childIdx != null) myChildren.add(childIdx)
                }
                return myIndex
            }

            visit(root, -1, 0)
            val finalized = list.mapIndexed { idx, node -> node.copy(children = childLinks[idx]) }
            return SpeakTree(finalized, app)
        }
    }
}

/** Pure conversation/UI text extractor with sender-grouping and multi-page deduplication. */
object HoverSpeakExtractor {
    private val TIME_ONLY_REGEX = Regex(
        """^(?:(?:today|yesterday|now|just now|edited|delivered|sent|read|sending|sms|rcs|mms)(?:[\s·•,-]+)?)+$""" +
            """|^(?:\d{1,2}:\d{2}(?:\s?[ap]\.?m\.?)?)$""" +
            """|^(?:(?:mon|tue|wed|thu|fri|sat|sun|monday|tuesday|wednesday|thursday|friday|saturday|sunday),?\s+)?""" +
            """(?:jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)[a-z]*\s+\d{1,2}(?:,?\s+\d{2,4})?(?:\s*[·•,]\s*\d{1,2}:\d{2}(?:\s?[ap]m)?)?$""" +
            """|^\d{1,2}/\d{1,2}/\d{2,4}$""",
        RegexOption.IGNORE_CASE,
    )

    private val UI_CHROME_LABELS = setOf(
        "copy", "copy code", "copy text", "share", "good response", "bad response",
        "thumbs up", "thumbs down", "like", "dislike", "regenerate", "retry", "edit",
        "reply", "forward", "react", "add reaction", "more", "more options", "listen",
        "read aloud", "stop", "send", "attach", "emoji", "download", "open", "collapse",
        "expand", "sources", "show sources", "modify response", "double-check response",
        "export", "pin", "delete", "select", "search", "close", "dismiss", "cancel",
    )

    private val AUTHOR_ID_HINTS = listOf("author", "sender", "username", "display_name", "user_name", "chat_name")
    private val OUTGOING_ID_HINTS = listOf("outgoing", "sent", "self", "user_message", "user_query", "prompt", "human")
    private val INCOMING_ID_HINTS = listOf("incoming", "received", "other", "assistant", "model", "response", "bot", "ai_")
    private val TIMESTAMP_ID_HINTS = listOf("timestamp", "time", "date", "status", "receipt", "delivery")
    private val SAID_PREFIX_REGEX = Regex("""^([^,:\n]{1,40}?)\s+said(?:\s*:|\s*,|\s+)""", RegexOption.IGNORE_CASE)

    fun previewAt(tree: SpeakTree, x: Int, y: Int): HoverPreview? {
        val hit = tree.hitTest(x, y) ?: return null
        val (row, list) = tree.resolveRow(hit)
        val text = extractText(tree, row).ifBlank { extractText(tree, hit) }
        val snippet = text.replace(Regex("\\s+"), " ").trim().take(80)
        return HoverPreview(
            bounds = if (!row.bounds.isEmpty) row.bounds else hit.bounds,
            label = snippet,
            rowIndex = row.index,
            listIndex = list?.index,
        )
    }

    /** Extracts a clean, untruncated string for a single hovered target. */
    fun extractSingle(tree: SpeakTree, x: Int, y: Int): Pair<String, SpeakBounds>? {
        val hit = tree.hitTest(x, y) ?: return null
        val (row, _) = tree.resolveRow(hit)
        val rowText = extractText(tree, row)
        if (rowText.isNotBlank()) return rowText to row.bounds
        val hitText = extractText(tree, hit)
        if (hitText.isNotBlank()) return hitText to hit.bounds
        return null
    }

    /** Extracts all message rows from [list], propagating Discord-style grouped author headers downward. */
    fun extractListMessages(tree: SpeakTree, list: SpeakNode): List<ExtractedMessage> {
        val rawRows = list.children
            .map { tree.nodes[it] }
            .filter { !it.bounds.isEmpty && !it.isEditable && it.bounds.intersects(list.bounds) }
            .sortedWith(compareBy<SpeakNode> { it.bounds.top }.thenBy { it.bounds.left })

        val result = mutableListOf<ExtractedMessage>()
        var runningAuthor: String? = null
        var runningSide: BubbleSide? = null

        for (row in rawRows) {
            val authorInfo = detectExplicitAuthor(tree, row)
            val text = extractText(tree, row, excludeAuthorNodeIndex = authorInfo?.first)
            if (text.isBlank()) continue
            val side = classifyBubbleSide(tree, row, list.bounds)
            val roleHint = detectRoleHint(tree, row)
            val explicitAuthor = authorInfo?.second
            val effectiveAuthor = when {
                explicitAuthor != null -> explicitAuthor
                // Continuation message in Discord/group chat: inherit author if same side and no role conflict.
                runningAuthor != null && side != BubbleSide.RIGHT && (runningSide == null || runningSide == side) -> runningAuthor
                else -> null
            }
            if (explicitAuthor != null) {
                runningAuthor = explicitAuthor
                runningSide = side
            } else if (side == BubbleSide.RIGHT) {
                runningAuthor = null
                runningSide = side
            }
            result.add(
                ExtractedMessage(
                    rowIndex = row.index,
                    bounds = row.bounds,
                    text = text,
                    author = effectiveAuthor,
                    sender = SenderSignature(effectiveAuthor, side, roleHint),
                    hasExplicitAuthor = explicitAuthor != null,
                )
            )
        }
        return result
    }

    /**
     * Collects clean, readable text from [node] and its descendants in reading order,
     * stripping UI button chrome, timestamps, and duplicate parent contentDescriptions.
     */
    fun extractText(tree: SpeakTree, node: SpeakNode, excludeAuthorNodeIndex: Int? = null): String {
        val parts = mutableListOf<String>()

        fun collect(current: SpeakNode) {
            if (current.isEditable || current.isPassword) return
            if (excludeAuthorNodeIndex != null && current.index == excludeAuthorNodeIndex) return
            if (isTimestampOrStatusNode(current)) return

            val beforeSize = parts.size
            for (childIdx in current.children) {
                collect(tree.nodes[childIdx])
            }
            val childrenAddedText = parts.size > beforeSize

            val ownText = current.text.trim()
            val ownDesc = current.contentDescription.trim()
            val candidate = when {
                ownText.isNotEmpty() -> ownText
                !childrenAddedText && ownDesc.isNotEmpty() -> ownDesc
                else -> ""
            }
            if (candidate.isNotEmpty() && !isNoiseText(candidate, current)) {
                val normalized = normalizeKey(candidate)
                val alreadyCovered = parts.any { existing ->
                    val existingNorm = normalizeKey(existing)
                    existingNorm == normalized || existingNorm.contains(normalized)
                }
                if (!alreadyCovered) {
                    if (childrenAddedText && ownText.isNotEmpty()) {
                        // Own text belongs before child additions if container itself has text.
                        parts.add(beforeSize, ownText)
                    } else {
                        parts.add(candidate)
                    }
                }
            }
        }

        collect(node)
        return parts.joinToString("\n").trim()
    }

    private fun isTimestampOrStatusNode(node: SpeakNode): Boolean {
        val idLower = node.viewId.lowercase()
        if (TIMESTAMP_ID_HINTS.any { idLower.contains(it) }) {
            val t = node.text.trim().ifEmpty { node.contentDescription.trim() }
            if (t.length <= 40) return true
        }
        return false
    }

    private fun isNoiseText(text: String, node: SpeakNode): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        if (TIME_ONLY_REGEX.matches(trimmed)) return true
        val lower = trimmed.lowercase()
        if (lower in UI_CHROME_LABELS && (node.isClickable || node.className.endsWith("Button") || node.className.endsWith("ImageButton") || node.className.endsWith("ImageView"))) {
            return true
        }
        // Short reaction counters like "👍 2" or "2" inside a button.
        if ((node.isClickable || node.className.endsWith("Button")) && trimmed.length <= 5 && trimmed.all { !it.isLetter() }) {
            return true
        }
        return false
    }

    private fun detectExplicitAuthor(tree: SpeakTree, row: SpeakNode): Pair<Int, String>? {
        val stack = ArrayDeque<SpeakNode>()
        stack.add(row)
        while (stack.isNotEmpty()) {
            val node = stack.removeFirst()
            val idLower = node.viewId.lowercase()
            if (AUTHOR_ID_HINTS.any { idLower.contains(it) }) {
                val label = node.text.trim().ifEmpty { node.contentDescription.trim() }
                if (label.isNotEmpty() && label.length <= 48 && !TIME_ONLY_REGEX.matches(label)) {
                    return node.index to label
                }
            }
            for (childIdx in node.children) stack.add(tree.nodes[childIdx])
        }
        // Fallback: Accessibility contentDescription pattern "<Name> said: ..."
        val desc = row.contentDescription.trim()
        val match = SAID_PREFIX_REGEX.find(desc)
        if (match != null) {
            val name = match.groupValues[1].trim()
            if (name.isNotEmpty()) return -1 to name
        }
        return null
    }

    private fun detectRoleHint(tree: SpeakTree, row: SpeakNode): String? {
        val stack = ArrayDeque<SpeakNode>()
        stack.add(row)
        while (stack.isNotEmpty()) {
            val node = stack.removeFirst()
            val idLower = node.viewId.lowercase()
            if (OUTGOING_ID_HINTS.any { idLower.contains(it) }) return "outgoing"
            if (INCOMING_ID_HINTS.any { idLower.contains(it) }) return "incoming"
            for (childIdx in node.children) stack.add(tree.nodes[childIdx])
        }
        return null
    }

    private fun classifyBubbleSide(tree: SpeakTree, row: SpeakNode, listBounds: SpeakBounds): BubbleSide {
        if (listBounds.width <= 0) return BubbleSide.FULL_WIDTH
        // Find the primary text-bearing bounds inside the row so full-width row wrappers don't hide alignment.
        val textBounds = collectTextBounds(tree, row)
        val effective = if (textBounds.isEmpty) row.bounds else textBounds
        val leftGap = (effective.left - listBounds.left).coerceAtLeast(0)
        val rightGap = (listBounds.right - effective.right).coerceAtLeast(0)
        val widthRatio = effective.width.toFloat() / listBounds.width.toFloat()
        if (widthRatio >= 0.78f) return BubbleSide.FULL_WIDTH
        val tolerance = (listBounds.width * 0.08f).toInt()
        return when {
            leftGap > rightGap + tolerance -> BubbleSide.RIGHT
            rightGap > leftGap + tolerance -> BubbleSide.LEFT
            else -> BubbleSide.CENTER
        }
    }

    private fun collectTextBounds(tree: SpeakTree, row: SpeakNode): SpeakBounds {
        var union = SpeakBounds.EMPTY
        val stack = ArrayDeque<SpeakNode>()
        stack.add(row)
        while (stack.isNotEmpty()) {
            val node = stack.removeFirst()
            if (node.isEditable || node.isPassword || isTimestampOrStatusNode(node)) continue
            val t = node.text.trim()
            if (t.isNotEmpty() && !isNoiseText(t, node) && !node.bounds.isEmpty) {
                union = union.union(node.bounds)
            }
            for (childIdx in node.children) stack.add(tree.nodes[childIdx])
        }
        return union
    }

    fun normalizeKey(text: String): String =
        text.lowercase().replace(Regex("\\s+"), " ").trim()
}

/**
 * Accumulates messages across one or more scrolled frames for [SpeakMode.SAME_SENDER]
 * or [SpeakMode.TO_END], deduplicating overlapping rows at frame seams.
 */
class ConversationCollector(
    private val mode: SpeakMode,
    private val maxChars: Int = DEFAULT_MAX_CHARS,
) {
    data class StepOutcome(
        val addedCount: Int,
        val shouldStop: Boolean,
    )

    private val collected = mutableListOf<ExtractedMessage>()
    private var anchorSender: SenderSignature? = null
    private var totalChars = 0

    val messageCount: Int get() = collected.size

    fun ingestInitial(messages: List<ExtractedMessage>, anchorRowIndex: Int): StepOutcome {
        val startIdx = messages.indexOfFirst { it.rowIndex == anchorRowIndex }
        if (startIdx < 0) return StepOutcome(0, shouldStop = true)
        val anchor = messages[startIdx]
        anchorSender = anchor.sender
        var added = 0
        for (i in startIdx until messages.size) {
            val msg = messages[i]
            if (mode == SpeakMode.SAME_SENDER && i > startIdx && !anchor.sender.matches(msg.sender)) {
                return StepOutcome(added, shouldStop = true)
            }
            if (!appendMessage(msg)) return StepOutcome(added, shouldStop = true)
            added++
        }
        return StepOutcome(added, shouldStop = mode == SpeakMode.SINGLE_ITEM)
    }

    fun ingestScrolledFrame(messages: List<ExtractedMessage>): StepOutcome {
        if (messages.isEmpty()) return StepOutcome(0, shouldStop = true)
        val startIndex = findContinuationStart(messages)
        if (startIndex >= messages.size) return StepOutcome(0, shouldStop = true)

        val expectedSender = anchorSender
        var added = 0
        for (i in startIndex until messages.size) {
            val msg = messages[i]
            if (mode == SpeakMode.SAME_SENDER && expectedSender != null && !expectedSender.matches(msg.sender)) {
                return StepOutcome(added, shouldStop = true)
            }
            if (!appendMessage(msg)) return StepOutcome(added, shouldStop = true)
            added++
        }
        return StepOutcome(added, shouldStop = added == 0)
    }

    fun buildText(): String {
        if (collected.isEmpty()) return ""
        val sb = StringBuilder()
        var lastSpokenAuthor: String? = null
        for (msg in collected) {
            if (sb.isNotEmpty()) sb.append("\n\n")
            if (mode == SpeakMode.TO_END && !msg.author.isNullOrBlank() &&
                !msg.author.equals(lastSpokenAuthor, ignoreCase = true)
            ) {
                sb.append(msg.author).append(": ")
                lastSpokenAuthor = msg.author
            }
            sb.append(msg.text)
        }
        return sb.toString().trim()
    }

    private fun appendMessage(msg: ExtractedMessage): Boolean {
        val needed = msg.text.length + 2
        if (collected.isNotEmpty() && totalChars + needed > maxChars) return false
        collected.add(msg)
        totalChars += needed
        return true
    }

    /**
     * Aligns the tail of [collected] against [messages] to find where newly revealed rows begin.
     */
    private fun findContinuationStart(messages: List<ExtractedMessage>): Int {
        if (collected.isEmpty()) return 0
        val newKeys = messages.map { it.fingerprint }
        val maxOverlap = minOf(collected.size, newKeys.size)
        for (overlap in maxOverlap downTo 1) {
            val tailKeys = collected.subList(collected.size - overlap, collected.size).map { it.fingerprint }
            // Check if tailKeys matches a contiguous window starting near the top of newKeys.
            val maxStart = newKeys.size - overlap
            for (pos in 0..maxStart) {
                var allMatch = true
                for (k in 0 until overlap) {
                    if (tailKeys[k] != newKeys[pos + k]) {
                        allMatch = false
                        break
                    }
                }
                if (allMatch) return pos + overlap
            }
        }
        // If no exact overlap found (e.g., fast scroll jumped past the entire prior viewport), take all new rows.
        return 0
    }

    companion object {
        const val DEFAULT_MAX_CHARS = 40_000
    }
}
