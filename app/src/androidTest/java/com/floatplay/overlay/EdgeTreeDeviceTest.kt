package com.floatplay.overlay

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EdgeTreeDeviceTest {
    @Test fun edgeTreePersistsAndSurvivesHideAllTools() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = ToolSettings.prefs(context)
        val origEnabled = OverlayService.edgeTreeEnabled(context)
        val origSide = ToolSettings.edgeTreeSide(context)
        val origY = ToolSettings.edgeTreeYRatio(context)
        val origHeight = ToolSettings.edgeTreeHeight(context)
        val origOpacity = ToolSettings.edgeTreeOpacity(context)
        val origMasterShown = prefs.getBoolean(OverlayService.KEY_MASTER_SHOWN, true)
        val origPlay = prefs.getBoolean(OverlayService.KEY_PLAY_ENABLED, false)
        try {
            prefs.edit()
                .putBoolean(OverlayService.KEY_EDGE_TREE_ENABLED, true)
                .putBoolean(OverlayService.KEY_PLAY_ENABLED, true)
                .apply()
            assertTrue(OverlayService.edgeTreeEnabled(context))
            assertTrue(OverlayService.shouldRun(context))

            // Hide-all clears active tools while keeping the slim edge launcher ready.
            OverlayService.clearEnabled(context)
            assertFalse(prefs.getBoolean(OverlayService.KEY_PLAY_ENABLED, false))
            assertTrue(OverlayService.edgeTreeEnabled(context))
            assertTrue(OverlayService.shouldRun(context))

            ToolSettings.setEdgeTreePosition(context, EdgeSide.RIGHT, 0.35f)
            ToolSettings.setEdgeTreeHeight(context, 92)
            ToolSettings.setEdgeTreeOpacity(context, 65)
            assertEquals(EdgeSide.RIGHT, ToolSettings.edgeTreeSide(context))
            assertEquals(0.35f, ToolSettings.edgeTreeYRatio(context), 0.001f)
            assertEquals(92, ToolSettings.edgeTreeHeight(context))
            assertEquals(65, ToolSettings.edgeTreeOpacity(context))

            ToolSettings.resetEdgeTreePosition(context)
            assertEquals(EdgeSide.LEFT, ToolSettings.edgeTreeSide(context))
            assertEquals(ToolSettings.DEFAULT_EDGE_Y_RATIO, ToolSettings.edgeTreeYRatio(context), 0.001f)
        } finally {
            prefs.edit()
                .putBoolean(OverlayService.KEY_EDGE_TREE_ENABLED, origEnabled)
                .putBoolean(OverlayService.KEY_MASTER_SHOWN, origMasterShown)
                .putBoolean(OverlayService.KEY_PLAY_ENABLED, origPlay)
                .apply()
            ToolSettings.setEdgeTreePosition(context, origSide, origY)
            ToolSettings.setEdgeTreeHeight(context, origHeight)
            ToolSettings.setEdgeTreeOpacity(context, origOpacity)
        }
    }
}
