package com.floatplay.overlay

import java.util.Locale

/** Lightweight snapshot of a foreground window used for pure JVM-testable surface detection. */
data class SurfaceWindowInfo(
    val packageName: String,
    val windowTitle: String = "",
    val urlBarTexts: List<String> = emptyList(),
    val viewIds: Set<String> = emptySet(),
    val labels: List<String> = emptyList(),
    val hasUrlBar: Boolean = urlBarTexts.isNotEmpty(),
)

/**
 * Strictly restricts the AI Model tool to the 5 allowed interfaces:
 * 1. Gemini native app (`com.google.android.googlequicksearchbox` / Gemini window)
 * 2. Gemini webpage (`gemini.google.com` in any browser)
 * 3. Antigravity native app (`com.google.android.apps.antigravity`)
 * 4. Antigravity webpage (`antigravity.google.com` in any browser)
 * 5. Antigravity PWA (`org.chromium.webapk.*` or Chromium WebappActivity hosting Antigravity)
 */
object AiSurfaceDetector {
    const val PKG_GOOGLE_APP = "com.google.android.googlequicksearchbox"
    const val PKG_BARD_STUB = "com.google.android.apps.bard"
    const val PKG_ANTIGRAVITY = "com.google.android.apps.antigravity"

    const val HOST_GEMINI = "gemini.google.com"
    const val HOST_ANTIGRAVITY = "antigravity.google.com"

    val BROWSER_PACKAGES = setOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "org.mozilla.firefox",
        "org.mozilla.firefox_beta",
        "org.mozilla.fenix",
        "org.mozilla.focus",
        "com.brave.browser",
        "com.brave.browser_beta",
        "com.brave.browser_nightly",
        "com.microsoft.emmx",
        "com.sec.android.app.sbrowser",
        "com.opera.browser",
        "com.opera.gx",
        "com.opera.mini.native",
        "com.vivaldi.browser",
        "com.duckduckgo.mobile.android",
        "com.kiwibrowser.browser",
        "org.cromite.cromite",
        "app.vanadium.browser",
        "mark.via.gp",
    )

    private val ADDRESS_BAR_LEAF_IDS = setOf(
        "url_bar",
        "location_bar",
        "location_bar_edit_text",
        "mozac_browser_toolbar_url_view",
        "mozac_browser_toolbar_edit_url_view",
        "ADDRESSBAR_URL_BOX",
        "url_field",
        "omnibox_text_field",
        "url_edit_text",
        "search_box_text",
        "address_bar",
    )

    fun isBrowserPackage(pkg: String): Boolean =
        pkg in BROWSER_PACKAGES || pkg.startsWith("org.chromium.webapk.")

    fun isAddressBarId(viewId: String?): Boolean {
        if (viewId.isNullOrEmpty()) return false
        val leaf = viewId.substringAfterLast('/')
        return leaf in ADDRESS_BAR_LEAF_IDS || viewId in ADDRESS_BAR_LEAF_IDS
    }

    fun detect(info: SurfaceWindowInfo): AiSurface? {
        val pkg = info.packageName
        if (pkg.isEmpty()) return null

        // 1. Gemini native app (runs inside Google app as robin.main.MainActivity with title "Gemini").
        if (pkg == PKG_GOOGLE_APP) {
            val isGeminiWindow = info.windowTitle.equals("Gemini", ignoreCase = true) ||
                info.viewIds.any {
                    it.endsWith(":id/assistant_robin_chat_compose_toolbar") ||
                        it.endsWith(":id/assistant_robin_main_activity") ||
                        it.endsWith(":id/assistant_robin_conversation_container")
                }
            return if (isGeminiWindow) AiSurface.GEMINI_APP else null
        }

        // 3. Antigravity native app.
        if (pkg == PKG_ANTIGRAVITY) {
            return AiSurface.ANTIGRAVITY_APP
        }

        // 2, 4, 5. Any browser tab or installed Chromium WebAPK / PWA.
        if (isBrowserPackage(pkg) || info.hasUrlBar) {
            val hosts = info.urlBarTexts.mapNotNull(AiModelParsing::extractBrowserHost)
            for (host in hosts) {
                if (host == HOST_GEMINI) return AiSurface.GEMINI_WEB
                if (host == HOST_ANTIGRAVITY) return AiSurface.ANTIGRAVITY_WEB
            }
            // If an explicit non-matching host is visible in the address bar, refuse to match.
            if (hosts.isNotEmpty()) return null

            // Fallback host scan in case an unfamiliar browser uses a non-standard address bar id.
            if (info.hasUrlBar) {
                for (label in info.labels) {
                    val host = AiModelParsing.extractBrowserHost(label) ?: continue
                    if (host == HOST_GEMINI) return AiSurface.GEMINI_WEB
                    if (host == HOST_ANTIGRAVITY) return AiSurface.ANTIGRAVITY_WEB
                }
            }

            // No visible URL host (standalone PWA, or Chrome scrolled / keyboard hiding url_bar).
            val titleLower = info.windowTitle.lowercase(Locale.ROOT)
            val hasAgyDom = "antigravity.agentSidePanelInputBox" in info.viewIds ||
                info.labels.any {
                    it.startsWith("Select model, current:", ignoreCase = true) ||
                        it.equals("No Model Selected", ignoreCase = true)
                }
            val hasAgyTitle = !info.hasUrlBar && (titleLower == "antigravity" || titleLower.startsWith("antigravity "))
            if (hasAgyTitle || hasAgyDom) {
                return if (info.hasUrlBar) AiSurface.ANTIGRAVITY_WEB else AiSurface.ANTIGRAVITY_PWA
            }

            val hasGeminiDom = info.labels.any {
                it.startsWith("Open mode picker, currently", ignoreCase = true) ||
                    it.equals("Open mode picker", ignoreCase = true)
            }
            if (hasGeminiDom) {
                return AiSurface.GEMINI_WEB
            }
        }

        return null
    }
}
