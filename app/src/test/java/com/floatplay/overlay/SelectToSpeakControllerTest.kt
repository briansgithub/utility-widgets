package com.floatplay.overlay

import org.junit.Assert.*
import org.junit.Test

class SelectToSpeakControllerTest {
    private class FakeStore(
        var readable: Boolean = true,
        var writable: Boolean = true,
        val unreadableKeys: Set<String> = emptySet(),
    ) : SelectToSpeakStore {
        val secure = mutableMapOf<String, String>()
        val writes = mutableListOf<Pair<String, String>>()

        override fun secureString(key: String): String? {
            if (!readable || key in unreadableKeys) throw SecurityException("restricted read: $key")
            return secure[key]
        }

        override fun putSecureString(key: String, value: String): Boolean {
            if (!writable) throw SecurityException("restricted write")
            secure[key] = value
            writes.add(key to value)
            return true
        }
    }

    @Test fun toggleEnablesServiceAndButtonShortcutThenDisablesBoth() {
        val store = FakeStore()
        val controller = SelectToSpeakController(store)

        assertFalse(controller.isActive())
        assertEquals(true, controller.toggle())
        assertTrue(controller.isActive())
        assertEquals("1", store.secure[SelectToSpeak.ACCESSIBILITY_ENABLED])
        assertEquals(SelectToSpeak.DEFAULT_COMPONENT, store.secure[SelectToSpeak.ENABLED_SERVICES])
        assertEquals(SelectToSpeak.DEFAULT_COMPONENT, store.secure[SelectToSpeak.BUTTON_TARGETS])

        assertEquals(false, controller.toggle())
        assertFalse(controller.isActive())
        assertEquals("", store.secure[SelectToSpeak.ENABLED_SERVICES])
        assertEquals("", store.secure[SelectToSpeak.BUTTON_TARGETS])
    }

    @Test fun togglePreservesOtherShortcutsAndAccessibilityServices() {
        val otherButton = "com.android.systemui.accessibility.accessibilitymenu/com.android.systemui.accessibility.accessibilitymenu.AccessibilityMenuService"
        val otherQs = "com.android.server.accessibility/ColorInversion:com.android.server.accessibility/ReduceBrightColors"
        val otherServices = "com.floatplay.overlay/com.floatplay.overlay.MacroAccessibilityService:net.dinglisch.android.taskerm/net.dinglisch.android.taskerm.MyAccessibilityService"
        val store = FakeStore().apply {
            secure[SelectToSpeak.ACCESSIBILITY_ENABLED] = "1"
            secure[SelectToSpeak.BUTTON_TARGETS] = otherButton
            secure[SelectToSpeak.QS_TARGETS] = otherQs
            secure[SelectToSpeak.ENABLED_SERVICES] = otherServices
        }
        val controller = SelectToSpeakController(store)

        assertEquals(true, controller.toggle())
        assertEquals("$otherServices:${SelectToSpeak.DEFAULT_COMPONENT}", store.secure[SelectToSpeak.ENABLED_SERVICES])
        assertEquals("$otherButton:${SelectToSpeak.DEFAULT_COMPONENT}", store.secure[SelectToSpeak.BUTTON_TARGETS])
        assertEquals(otherQs, store.secure[SelectToSpeak.QS_TARGETS])
        assertEquals(
            listOf(SelectToSpeak.ENABLED_SERVICES, SelectToSpeak.BUTTON_TARGETS),
            store.writes.map { it.first },
        )

        store.writes.clear()
        assertEquals(false, controller.toggle())
        assertEquals(otherButton, store.secure[SelectToSpeak.BUTTON_TARGETS])
        assertEquals(otherQs, store.secure[SelectToSpeak.QS_TARGETS])
        assertEquals(otherServices, store.secure[SelectToSpeak.ENABLED_SERVICES])
        assertEquals("1", store.secure[SelectToSpeak.ACCESSIBILITY_ENABLED])
        assertEquals(
            listOf(SelectToSpeak.BUTTON_TARGETS, SelectToSpeak.ENABLED_SERVICES),
            store.writes.map { it.first },
        )
    }

    @Test fun partialStateIsCompletedWhenToggledOn() {
        val store = FakeStore().apply {
            secure[SelectToSpeak.ACCESSIBILITY_ENABLED] = "1"
            secure[SelectToSpeak.BUTTON_TARGETS] = SelectToSpeak.DEFAULT_COMPONENT
        }
        val controller = SelectToSpeakController(store)

        // Shortcut alone without enabled service is not fully active; toggling completes setup.
        assertFalse(controller.isActive())
        assertEquals(true, controller.toggle())
        assertTrue(controller.isActive())
        assertEquals(SelectToSpeak.DEFAULT_COMPONENT, store.secure[SelectToSpeak.ENABLED_SERVICES])
        assertEquals(SelectToSpeak.DEFAULT_COMPONENT, store.secure[SelectToSpeak.BUTTON_TARGETS])
    }

    @Test fun turningOffClearsSelectToSpeakFromAllShortcutAndServiceKeys() {
        val otherQs = "com.android.server.accessibility/OneHandedMode"
        val otherService = "com.floatplay.overlay/com.floatplay.overlay.TabAccessibilityService"
        val store = FakeStore().apply {
            secure[SelectToSpeak.ACCESSIBILITY_ENABLED] = "1"
            secure[SelectToSpeak.QS_TARGETS] = "$otherQs:${SelectToSpeak.DEFAULT_COMPONENT}"
            secure[SelectToSpeak.ENABLED_SERVICES] = "$otherService:${SelectToSpeak.DEFAULT_COMPONENT}"
            secure[SelectToSpeak.GESTURE_TARGETS] = SelectToSpeak.DEFAULT_COMPONENT
        }
        val controller = SelectToSpeakController(store)

        assertTrue(controller.isActive())
        assertEquals(false, controller.toggle())
        assertFalse(controller.isActive())
        assertEquals(otherQs, store.secure[SelectToSpeak.QS_TARGETS])
        assertEquals(otherService, store.secure[SelectToSpeak.ENABLED_SERVICES])
        assertEquals("", store.secure[SelectToSpeak.GESTURE_TARGETS])
        assertFalse(store.writes.any { it.first == SelectToSpeak.BUTTON_TARGETS })
    }

    @Test fun matchesShortAndFullComponentNames() {
        val shortTarget = "com.example.pkg/.SelectToSpeakService"
        val fullTarget = "com.example.pkg/com.example.pkg.SelectToSpeakService"
        assertTrue(SelectToSpeakController.matchesComponent(shortTarget, fullTarget))
        assertTrue(SelectToSpeakController.matchesComponent(fullTarget, shortTarget))
        assertFalse(SelectToSpeakController.matchesComponent("com.example.other/.SelectToSpeakService", fullTarget))
    }

    @Test fun readingStateNeverWritesAnything() {
        val store = FakeStore()
        val controller = SelectToSpeakController(store)
        repeat(3) { controller.isActive() }
        assertTrue(store.writes.isEmpty())
    }

    @Test fun securityExceptionOnWriteReturnsNull() {
        val store = FakeStore(writable = false)
        val controller = SelectToSpeakController(store)
        assertNull(controller.toggle())
    }

    @Test fun securityExceptionOnReadTreatsAsInactive() {
        val store = FakeStore(readable = false)
        val controller = SelectToSpeakController(store)
        assertFalse(controller.isActive())
    }

    @Test fun hiddenOptionalShortcutKeysThrowingSecurityExceptionDoNotBreakToggle() {
        val otherService = "com.floatplay.overlay/com.floatplay.overlay.MacroAccessibilityService"
        val store = FakeStore(
            unreadableKeys = setOf(SelectToSpeak.QS_TARGETS, SelectToSpeak.GESTURE_TARGETS),
        ).apply {
            secure[SelectToSpeak.ACCESSIBILITY_ENABLED] = "1"
            secure[SelectToSpeak.ENABLED_SERVICES] = otherService
        }
        val controller = SelectToSpeakController(store)

        assertFalse(controller.isActive())
        assertEquals(true, controller.toggle())
        assertTrue(controller.isActive())
        assertEquals("$otherService:${SelectToSpeak.DEFAULT_COMPONENT}", store.secure[SelectToSpeak.ENABLED_SERVICES])
        assertEquals(SelectToSpeak.DEFAULT_COMPONENT, store.secure[SelectToSpeak.BUTTON_TARGETS])

        assertEquals(false, controller.toggle())
        assertFalse(controller.isActive())
        assertEquals(otherService, store.secure[SelectToSpeak.ENABLED_SERVICES])
        assertEquals("", store.secure[SelectToSpeak.BUTTON_TARGETS])
    }
}
