package com.floatplay.overlay

import org.junit.Assert.*
import org.junit.Test

class HoverSpeakExtractorTest {
    private class TreeBuilder {
        private val nodes = mutableListOf<SpeakNode>()
        private val childrenMap = mutableListOf<MutableList<Int>>()

        fun add(
            parent: Int = -1,
            viewId: String = "",
            className: String = "android.view.ViewGroup",
            text: String = "",
            contentDescription: String = "",
            bounds: SpeakBounds = SpeakBounds(0, 0, 1080, 2400),
            isScrollable: Boolean = false,
            isClickable: Boolean = false,
            isEditable: Boolean = false,
            isCollection: Boolean = false,
            isCollectionItem: Boolean = false,
        ): Int {
            val idx = nodes.size
            val depth = if (parent >= 0) nodes[parent].depth + 1 else 0
            nodes.add(
                SpeakNode(
                    index = idx,
                    parentIndex = parent,
                    depth = depth,
                    packageName = "com.example.chat",
                    viewId = viewId,
                    className = className,
                    text = text,
                    contentDescription = contentDescription,
                    bounds = bounds,
                    isScrollable = isScrollable,
                    isClickable = isClickable,
                    isEditable = isEditable,
                    isCollection = isCollection,
                    isCollectionItem = isCollectionItem,
                )
            )
            childrenMap.add(mutableListOf())
            if (parent >= 0) childrenMap[parent].add(idx)
            return idx
        }

        fun build(): SpeakTree = SpeakTree(
            nodes.mapIndexed { i, n -> n.copy(children = childrenMap[i]) },
            "com.example.chat",
        )
    }

    @Test fun singleExtractionPreservesLongAiReplyAndFiltersUiChrome() {
        val longParagraph1 = "Here is a comprehensive technical explanation of how Android Accessibility services interact with Select to Speak across multiple windows and viewports without losing focus or truncating content beyond one hundred sixty characters."
        val longParagraph2 = "Second paragraph with additional architectural details that should also be read aloud cleanly."
        val b = TreeBuilder()
        val root = b.add()
        val list = b.add(root, className = "androidx.recyclerview.widget.RecyclerView", bounds = SpeakBounds(0, 100, 1080, 2100), isScrollable = true, isCollection = true)
        val aiRow = b.add(list, viewId = "com.example.chat:id/assistant_turn", bounds = SpeakBounds(40, 200, 1040, 900), isCollectionItem = true)
        b.add(aiRow, className = "android.widget.TextView", text = longParagraph1, bounds = SpeakBounds(40, 200, 1040, 500))
        b.add(aiRow, className = "android.widget.TextView", text = longParagraph2, bounds = SpeakBounds(40, 520, 1040, 760))
        b.add(aiRow, className = "android.widget.Button", text = "Copy", bounds = SpeakBounds(40, 800, 180, 880), isClickable = true)
        b.add(aiRow, className = "android.widget.ImageButton", contentDescription = "Good response", bounds = SpeakBounds(200, 800, 300, 880), isClickable = true)
        b.add(aiRow, viewId = "com.example.chat:id/timestamp", className = "android.widget.TextView", text = "4:35 PM", bounds = SpeakBounds(900, 800, 1040, 860))

        val tree = b.build()
        val extracted = HoverSpeakExtractor.extractSingle(tree, 500, 350)
        assertNotNull(extracted)
        val (text, bounds) = extracted!!
        assertEquals("$longParagraph1\n$longParagraph2", text)
        assertEquals(SpeakBounds(40, 200, 1040, 900), bounds)
    }

    @Test fun sameSenderGroupsLeftAlignedSmsMessagesAndStopsAtOutgoingReply() {
        val b = TreeBuilder()
        val root = b.add()
        val list = b.add(root, className = "androidx.recyclerview.widget.RecyclerView", bounds = SpeakBounds(0, 100, 1080, 2100), isScrollable = true)

        // Incoming #1 (left)
        val r1 = b.add(list, bounds = SpeakBounds(0, 150, 1080, 320))
        b.add(r1, className = "android.widget.TextView", text = "Hey are you free?", bounds = SpeakBounds(40, 160, 520, 260))
        b.add(r1, className = "android.widget.TextView", text = "1:26 PM", bounds = SpeakBounds(40, 270, 180, 310))

        // Incoming #2 (left)
        val r2 = b.add(list, bounds = SpeakBounds(0, 340, 1080, 500))
        b.add(r2, className = "android.widget.TextView", text = "I'm heading to Whole Foods.", bounds = SpeakBounds(40, 350, 620, 450))

        // Timestamp divider (should be skipped without breaking streak)
        val divider = b.add(list, bounds = SpeakBounds(0, 510, 1080, 560))
        b.add(divider, className = "android.widget.TextView", text = "Now", bounds = SpeakBounds(480, 515, 600, 555))

        // Incoming #3 (left)
        val r3 = b.add(list, bounds = SpeakBounds(0, 570, 1080, 700))
        b.add(r3, className = "android.widget.TextView", text = "Need anything?", bounds = SpeakBounds(40, 580, 440, 680))

        // Outgoing #4 (right) — different sender!
        val r4 = b.add(list, bounds = SpeakBounds(0, 720, 1080, 880))
        b.add(r4, className = "android.widget.TextView", text = "Yes, ginger please!", bounds = SpeakBounds(500, 730, 1040, 830))

        val tree = b.build()
        val messages = HoverSpeakExtractor.extractListMessages(tree, tree.nodes[list])
        assertEquals(4, messages.size)

        val collector = ConversationCollector(SpeakMode.SAME_SENDER)
        val outcome = collector.ingestInitial(messages, r1)
        assertTrue(outcome.shouldStop)
        assertEquals(3, outcome.addedCount)
        assertEquals(
            "Hey are you free?\n\nI'm heading to Whole Foods.\n\nNeed anything?",
            collector.buildText(),
        )
    }

    @Test fun sameSenderPropagatesDiscordAuthorHeadersAcrossContinuationRows() {
        val b = TreeBuilder()
        val root = b.add()
        val list = b.add(root, className = "androidx.recyclerview.widget.RecyclerView", bounds = SpeakBounds(0, 100, 1080, 2100), isScrollable = true)

        // Alice message 1 (has author header)
        val a1 = b.add(list, bounds = SpeakBounds(0, 120, 1080, 300))
        b.add(a1, viewId = "com.discord:id/chat_list_adapter_item_text_author", className = "android.widget.TextView", text = "Alice", bounds = SpeakBounds(120, 125, 300, 170))
        b.add(a1, className = "android.widget.TextView", text = "First Discord message", bounds = SpeakBounds(120, 180, 900, 280))

        // Alice message 2 (continuation — no author header)
        val a2 = b.add(list, bounds = SpeakBounds(0, 310, 1080, 430))
        b.add(a2, className = "android.widget.TextView", text = "Follow-up without header", bounds = SpeakBounds(120, 320, 900, 420))

        // Bob message 1 (new author header)
        val b1 = b.add(list, bounds = SpeakBounds(0, 450, 1080, 620))
        b.add(b1, viewId = "com.discord:id/chat_list_adapter_item_text_author", className = "android.widget.TextView", text = "Bob", bounds = SpeakBounds(120, 455, 280, 500))
        b.add(b1, className = "android.widget.TextView", text = "Bob jumping in", bounds = SpeakBounds(120, 510, 880, 600))

        val tree = b.build()
        val messages = HoverSpeakExtractor.extractListMessages(tree, tree.nodes[list])
        assertEquals(3, messages.size)
        assertEquals("Alice", messages[0].author)
        assertEquals("Alice", messages[1].author)
        assertEquals("Bob", messages[2].author)

        val sameSender = ConversationCollector(SpeakMode.SAME_SENDER)
        val sameOutcome = sameSender.ingestInitial(messages, a1)
        assertTrue(sameOutcome.shouldStop)
        assertEquals("First Discord message\n\nFollow-up without header", sameSender.buildText())

        val toEnd = ConversationCollector(SpeakMode.TO_END)
        val endOutcome = toEnd.ingestInitial(messages, a1)
        assertFalse(endOutcome.shouldStop)
        assertEquals(
            "Alice: First Discord message\n\nFollow-up without header\n\nBob: Bob jumping in",
            toEnd.buildText(),
        )
    }

    @Test fun multiPageCollectorDeduplicatesOverlapAndStopsWhenNoNewRowsAppear() {
        fun msg(idx: Int, text: String, author: String? = null, side: BubbleSide = BubbleSide.LEFT) =
            ExtractedMessage(idx, SpeakBounds(0, idx * 100, 1000, idx * 100 + 80), text, author, SenderSignature(author, side), author != null)

        val frame1 = listOf(
            msg(1, "Old message above hover"),
            msg(2, "Start here"),
            msg(3, "Second message"),
            msg(4, "Third message"),
        )
        val frame2 = listOf(
            msg(10, "Third message"),
            msg(11, "Fourth message"),
            msg(12, "Fifth message"),
        )
        val frame3SameAsFrame2 = listOf(
            msg(20, "Third message"),
            msg(21, "Fourth message"),
            msg(22, "Fifth message"),
        )

        val collector = ConversationCollector(SpeakMode.TO_END)
        val o1 = collector.ingestInitial(frame1, anchorRowIndex = 2)
        assertEquals(3, o1.addedCount)
        assertFalse(o1.shouldStop)

        val o2 = collector.ingestScrolledFrame(frame2)
        assertEquals(2, o2.addedCount)
        assertFalse(o2.shouldStop)

        val o3 = collector.ingestScrolledFrame(frame3SameAsFrame2)
        assertEquals(0, o3.addedCount)
        assertTrue(o3.shouldStop)

        assertEquals(
            "Start here\n\nSecond message\n\nThird message\n\nFourth message\n\nFifth message",
            collector.buildText(),
        )
    }
}
