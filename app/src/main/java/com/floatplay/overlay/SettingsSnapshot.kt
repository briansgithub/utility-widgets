package com.floatplay.overlay

import android.content.Context
import android.provider.Settings

/** One background read of the settings screen's preferences and permission flags. */
internal data class SettingsSnapshot(
    val overlayReady: Boolean,
    val rotateReady: Boolean,
    val tabsAccess: Boolean,
    val photosAccess: Boolean,
    val macroAccess: Boolean,
    val selectToSpeakActive: Boolean,
    val masterEnabled: Boolean,
    val edgeTreeEnabled: Boolean,
    val enabled: Map<String, Boolean>,
    val taps: Map<String, Int>,
    val sizes: Map<String, Int>,
    val reverseSwipe: Boolean,
    val photosRotationPx: Int,
    val photosTranslationPx: Int,
    val speakMode: SpeakMode,
    val speakEngine: SpeakEngine,
    val speakAutoTurnOff: Boolean,
    val edgeTreeHeight: Int,
    val edgeTreeOpacity: Int,
    val aiAutoApply: Boolean,
    val aiCatalogs: Map<AiFamily, AiCatalog>,
    val aiDefaults: Map<AiFamily, AiSelectionTarget>,
) {
    companion object {
        fun load(context: Context): SettingsSnapshot {
            val prefs = ToolSettings.prefs(context)
            val tools = ToolSettings.tools + OverlayService.WIDGET_MASTER
            val families = listOf(AiFamily.GEMINI, AiFamily.ANTIGRAVITY_APP, AiFamily.ANTIGRAVITY_WEB)
            return SettingsSnapshot(
                overlayReady = context.overlayAllowed(),
                rotateReady = Settings.System.canWrite(context),
                tabsAccess = TabControls.accessibilityEnabled(context),
                photosAccess = PhotosCropService.accessibilityEnabled(context),
                macroAccess = MacroAccessibilityService.accessibilityEnabled(context),
                selectToSpeakActive = SelectToSpeak.isActive(context),
                masterEnabled = OverlayService.masterEnabled(context),
                edgeTreeEnabled = OverlayService.edgeTreeEnabled(context),
                enabled = ToolSettings.tools.associateWith { prefs.getBoolean(OverlayService.enabledKey(it), false) },
                taps = ToolSettings.tools.associateWith { ToolSettings.taps(context, it) },
                sizes = tools.associateWith { ToolSettings.size(context, it) },
                reverseSwipe = prefs.getBoolean(TabControls.REVERSE_SWIPE, false),
                photosRotationPx = prefs.getInt(PhotosCrop.KEY_ROTATION_PX, 0),
                photosTranslationPx = prefs.getInt(PhotosCrop.KEY_TRANSLATION_PX, 0),
                speakMode = ToolSettings.speakMode(context),
                speakEngine = ToolSettings.speakEngine(context),
                speakAutoTurnOff = ToolSettings.speakAutoTurnOff(context),
                edgeTreeHeight = ToolSettings.edgeTreeHeight(context),
                edgeTreeOpacity = ToolSettings.edgeTreeOpacity(context),
                aiAutoApply = AiModelCatalogStore.autoApplyEnabled(context),
                aiCatalogs = families.associateWith { AiModelCatalogStore.catalog(context, it) },
                aiDefaults = families.associateWith { AiModelCatalogStore.defaultTarget(context, it) },
            )
        }
    }
}
