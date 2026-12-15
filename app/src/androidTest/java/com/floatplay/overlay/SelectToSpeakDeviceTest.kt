package com.floatplay.overlay

import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SelectToSpeakDeviceTest {
    @Test fun toggleEnablesAndDisablesSelectToSpeakWithoutDisturbingOtherServices() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue("WRITE_SECURE_SETTINGS is required for this check", SelectToSpeak.available(context))
        val component = SelectToSpeak.resolveComponent(context)
        assertNotNull("Select to Speak must be installed on the test device", component)

        val resolver = context.contentResolver
        val originals = linkedMapOf<String, String?>()
        for (key in SelectToSpeak.OBSERVED_KEYS) {
            try {
                originals[key] = Settings.Secure.getString(resolver, key)
            } catch (_: SecurityException) {
                // Skip keys restricted on this Android version.
            }
        }
        try {
            // Start from Select to Speak disabled while preserving all other entries.
            instrumentation.runOnMainSync {
                val controller = SelectToSpeak.controller(context)!!
                assertTrue(controller.setActive(false))
                assertFalse(SelectToSpeak.isActive(context))
            }
            val baselineServices = SelectToSpeakController.parseEntries(
                Settings.Secure.getString(resolver, SelectToSpeak.ENABLED_SERVICES)
            )
            val baselineButtons = SelectToSpeakController.parseEntries(
                Settings.Secure.getString(resolver, SelectToSpeak.BUTTON_TARGETS)
            )

            // Toggle ON: enables both the service and the Accessibility button shortcut.
            instrumentation.runOnMainSync {
                assertEquals(true, SelectToSpeak.toggle(context))
                assertTrue(SelectToSpeak.isActive(context))
            }
            val servicesAfterOn = SelectToSpeakController.parseEntries(
                Settings.Secure.getString(resolver, SelectToSpeak.ENABLED_SERVICES)
            )
            val buttonsAfterOn = SelectToSpeakController.parseEntries(
                Settings.Secure.getString(resolver, SelectToSpeak.BUTTON_TARGETS)
            )
            assertTrue(servicesAfterOn.any { SelectToSpeakController.matchesComponent(it, component!!) })
            assertTrue(buttonsAfterOn.any { SelectToSpeakController.matchesComponent(it, component!!) })
            assertTrue(servicesAfterOn.containsAll(baselineServices))
            assertTrue(buttonsAfterOn.containsAll(baselineButtons))

            // Toggle OFF: disables Select to Speak and removes its shortcut while preserving others.
            instrumentation.runOnMainSync {
                assertEquals(false, SelectToSpeak.toggle(context))
                assertFalse(SelectToSpeak.isActive(context))
            }
            val servicesAfterOff = SelectToSpeakController.parseEntries(
                Settings.Secure.getString(resolver, SelectToSpeak.ENABLED_SERVICES)
            )
            val buttonsAfterOff = SelectToSpeakController.parseEntries(
                Settings.Secure.getString(resolver, SelectToSpeak.BUTTON_TARGETS)
            )
            assertFalse(servicesAfterOff.any { SelectToSpeakController.matchesComponent(it, component!!) })
            assertFalse(buttonsAfterOff.any { SelectToSpeakController.matchesComponent(it, component!!) })
            assertEquals(baselineServices, servicesAfterOff)
            assertEquals(baselineButtons, buttonsAfterOff)
        } finally {
            for ((key, value) in originals) {
                Settings.Secure.putString(resolver, key, value.orEmpty())
            }
        }
    }
}
