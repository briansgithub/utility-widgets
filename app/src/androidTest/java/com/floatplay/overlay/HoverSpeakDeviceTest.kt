package com.floatplay.overlay

import android.content.ComponentName
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HoverSpeakDeviceTest {
    @Test fun selectToSpeakPopupIntentResolvesOnDevice() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val component = ComponentName(SelectToSpeak.DEFAULT_PACKAGE, HoverSpeakController.POPUP_ACTIVITY_CLASS)
        val intent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
            this.component = component
            type = "text/plain"
            putExtra(Intent.EXTRA_PROCESS_TEXT, "Test")
        }
        val resolved = context.packageManager.resolveActivity(intent, 0)
        assertNotNull("SelectToSpeakPopupActivity must resolve for ACTION_PROCESS_TEXT", resolved)
    }

    @Test fun speakSettingsPersistAcrossModesAndEngines() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val origMode = ToolSettings.speakMode(context)
        val origEngine = ToolSettings.speakEngine(context)
        val origAutoOff = ToolSettings.speakAutoTurnOff(context)
        try {
            ToolSettings.setSpeakMode(context, SpeakMode.SAME_SENDER)
            assertEquals(SpeakMode.SAME_SENDER, ToolSettings.speakMode(context))
            ToolSettings.setSpeakMode(context, SpeakMode.TO_END)
            assertEquals(SpeakMode.TO_END, ToolSettings.speakMode(context))
            ToolSettings.setSpeakEngine(context, SpeakEngine.ON_SCREEN)
            assertEquals(SpeakEngine.ON_SCREEN, ToolSettings.speakEngine(context))
            ToolSettings.setSpeakAutoTurnOff(context, true)
            assertTrue(ToolSettings.speakAutoTurnOff(context))
        } finally {
            ToolSettings.setSpeakMode(context, origMode)
            ToolSettings.setSpeakEngine(context, origEngine)
            ToolSettings.setSpeakAutoTurnOff(context, origAutoOff)
        }
    }
}
