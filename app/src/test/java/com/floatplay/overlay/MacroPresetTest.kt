package com.floatplay.overlay

import org.junit.Assert.*
import org.junit.Test

class MacroPresetTest {
    private val controls = listOf(MacroStep(MacroAction.TAP, MacroSelector(label = "Archive")))

    @Test fun matchesNamedControlInsideItsOriginalParent() {
        val expected = MacroSelector("app:id/item", "Button", "Archive", "app:id/menu")
        assertTrue(expected.matches(expected))
        assertFalse(expected.matches(expected.copy(label = "Delete")))
        assertFalse(expected.matches(expected.copy(parentId = "app:id/sidebar")))
        assertFalse(MacroSelector().matches(expected))
    }

    @Test fun picksNativeAndVerifiedWebsiteRecordingsAndRequiresManualWhenUnknown() {
        val native = MacroRecording(MacroScope("claude.android"), controls)
        val web = MacroRecording(MacroScope("com.android.chrome", "https://example.com", true), controls)
        val preset = MacroPreset(name = "Archive thread", recordings = listOf(native, web))
        assertEquals(native, preset.automatic(native.scope))
        assertEquals(web, preset.automatic(MacroScope("org.mozilla.firefox", "https://example.com", true)))
        val unidentified = MacroScope("com.android.chrome", browser = true)
        assertNull(preset.automatic(unidentified))
        assertTrue(web.scope.canChoose(unidentified))
        val other = unidentified.copy(origin = "https://other.example.com")
        assertNull(preset.automatic(other))
        assertFalse(web.scope.canChoose(other))
    }

    @Test fun replacesOnlyTheSelectedAppRecording() {
        val first = MacroRecording(MacroScope("claude.android"), controls)
        val second = MacroRecording(MacroScope("codex.android"), controls)
        val replacement = first.copy(steps = listOf(MacroStep(MacroAction.HOLD, MacroSelector(label = "More"))))
        val preset = MacroPreset(name = "Archive", recordings = listOf(first, second)).withRecording(replacement)
        assertEquals(replacement, preset.automatic(first.scope))
        assertEquals(second, preset.automatic(second.scope))
        assertEquals(2, preset.recordings.size)
    }

    @Test fun webOriginsIgnorePathsButDistinguishHostsSchemesAndPorts() {
        assertEquals("https://example.com", macroWebOrigin("https://Example.COM/path?key=value"))
        assertEquals("https://example.com", macroWebOrigin("https://example.com:443/path"))
        assertEquals("http://example.com:8443", macroWebOrigin("http://example.com:8443/"))
        assertEquals("https://example.com", macroWebOrigin("https://example.com"))
        assertNull(macroWebOrigin("https://example.com@other.test"))
        assertNull(macroWebOrigin("https://example.com a search"))
        assertNull(macroWebOrigin("example.com/path"))
    }

    @Test fun verificationRequiresTheMarkedRowToLeaveAnIdentifiableViewport() {
        val shape = MacroSelector("app:id/row", "Row")
        val target = MacroItem(shape, "Thread", listOf("Thread", "Tuesday"))
        val duplicateTitle = MacroItem(shape, "Thread", listOf("Thread", "Wednesday"))
        val neighbor = MacroItem(shape, "Other thread", listOf("Other thread"))
        val before = listOf(duplicateTitle, target, neighbor)
        assertTrue(macroRemovalObserved(target, before, listOf(neighbor, duplicateTitle)))
        assertFalse(macroRemovalObserved(target, before, listOf(target, neighbor)))
        assertFalse(macroRemovalObserved(target, before + target, listOf(neighbor)))
        assertFalse(macroRemovalObserved(target, before, emptyList()))
        assertTrue(macroRemovalObserved(target, listOf(target), emptyList()))
    }

    @Test fun insertsSnippetAtCursorOrReplacesOnlyTheSelection() {
        assertEquals(MacroInsertion("Start [text] end", 12, false), insertMacroSnippet("Start  end", 6, 6, "[text]"))
        assertEquals(MacroInsertion("Start ok end", 8, false), insertMacroSnippet("Start old end", 9, 6, "ok"))
        assertEquals(MacroInsertion("Draft\nDetails", 13, true), insertMacroSnippet("Draft", -1, -1, "\nDetails"))
        assertEquals(MacroInsertion("Details", 7, false), insertMacroSnippet("", -1, -1, "Details"))
    }
}
