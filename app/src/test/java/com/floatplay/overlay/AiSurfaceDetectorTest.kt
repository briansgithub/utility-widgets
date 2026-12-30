package com.floatplay.overlay

import org.junit.Assert.*
import org.junit.Test

class AiSurfaceDetectorTest {
    @Test fun detectsGeminiNativeAppAndRejectsGoogleSearch() {
        assertEquals(
            AiSurface.GEMINI_APP,
            AiSurfaceDetector.detect(
                SurfaceWindowInfo(
                    packageName = AiSurfaceDetector.PKG_GOOGLE_APP,
                    windowTitle = "Gemini",
                    viewIds = setOf("com.google.android.googlequicksearchbox:id/assistant_robin_chat_compose_toolbar"),
                ),
            ),
        )
        assertNull(
            AiSurfaceDetector.detect(
                SurfaceWindowInfo(
                    packageName = AiSurfaceDetector.PKG_GOOGLE_APP,
                    windowTitle = "Google",
                    viewIds = setOf("com.google.android.googlequicksearchbox:id/googleapp_discover_feed"),
                ),
            ),
        )
    }

    @Test fun detectsGeminiWebInMultipleBrowsersIncludingBareUrls() {
        for (browser in listOf("com.android.chrome", "org.mozilla.firefox", "com.brave.browser", "com.microsoft.emmx")) {
            assertEquals(
                AiSurface.GEMINI_WEB,
                AiSurfaceDetector.detect(
                    SurfaceWindowInfo(
                        packageName = browser,
                        urlBarTexts = listOf("gemini.google.com/app"),
                        hasUrlBar = true,
                    ),
                ),
            )
            assertEquals(
                AiSurface.GEMINI_WEB,
                AiSurfaceDetector.detect(
                    SurfaceWindowInfo(
                        packageName = browser,
                        urlBarTexts = listOf("https://gemini.google.com/app/abc123"),
                        hasUrlBar = true,
                    ),
                ),
            )
        }
        assertEquals(
            AiSurface.GEMINI_WEB,
            AiSurfaceDetector.detect(
                SurfaceWindowInfo(
                    packageName = "com.android.chrome",
                    labels = listOf("Open mode picker, currently Neon High"),
                    hasUrlBar = true,
                ),
            ),
        )
    }

    @Test fun detectsAntigravityNativeApp() {
        assertEquals(
            AiSurface.ANTIGRAVITY_APP,
            AiSurfaceDetector.detect(
                SurfaceWindowInfo(packageName = AiSurfaceDetector.PKG_ANTIGRAVITY),
            ),
        )
    }

    @Test fun detectsAntigravityWebInBrowsers() {
        assertEquals(
            AiSurface.ANTIGRAVITY_WEB,
            AiSurfaceDetector.detect(
                SurfaceWindowInfo(
                    packageName = "com.android.chrome",
                    urlBarTexts = listOf("antigravity.google.com/remote"),
                    hasUrlBar = true,
                ),
            ),
        )
        assertEquals(
            AiSurface.ANTIGRAVITY_WEB,
            AiSurfaceDetector.detect(
                SurfaceWindowInfo(
                    packageName = "org.mozilla.firefox",
                    urlBarTexts = listOf("https://antigravity.google.com/"),
                    hasUrlBar = true,
                ),
            ),
        )
    }

    @Test fun detectsAntigravityPwaWithoutUrlBar() {
        assertEquals(
            AiSurface.ANTIGRAVITY_PWA,
            AiSurfaceDetector.detect(
                SurfaceWindowInfo(
                    packageName = "com.android.chrome",
                    windowTitle = "Antigravity",
                    viewIds = setOf("antigravity.agentSidePanelInputBox"),
                    labels = listOf("No Model Selected"),
                    hasUrlBar = false,
                ),
            ),
        )
    }

    @Test fun rejectsUnrelatedAppsAndSites() {
        assertNull(
            AiSurfaceDetector.detect(
                SurfaceWindowInfo(
                    packageName = "com.android.chrome",
                    urlBarTexts = listOf("news.ycombinator.com"),
                    hasUrlBar = true,
                ),
            ),
        )
        assertNull(
            AiSurfaceDetector.detect(
                SurfaceWindowInfo(
                    packageName = "com.android.chrome",
                    windowTitle = "Some Other PWA",
                    labels = listOf("Home", "Settings"),
                    hasUrlBar = false,
                ),
            ),
        )
        assertNull(
            AiSurfaceDetector.detect(
                SurfaceWindowInfo(packageName = "com.android.settings", windowTitle = "Settings"),
            ),
        )
    }
}
